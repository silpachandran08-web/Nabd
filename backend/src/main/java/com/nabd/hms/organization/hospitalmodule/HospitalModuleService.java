package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.Entitlements;
import com.nabd.hms.organization.api.HospitalModuleOpenRecords;
import com.nabd.hms.organization.api.HospitalModules;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * HOS-002: reads and changes the mode of each hospital module. Switching to native needs the plan to include the module; leaving native
 * is refused while the module reports open records (split truth). A change needs a reason, writes an audit row (old mode, new mode,
 * actor, reason) and publishes organization.hospital_module.mode_changed.v1, all in one transaction. No external call is made here.
 * shortcut: every read is one indexed query; the class-C cache invalidated by the event (ADR-04) waits until a module reads the mode on a hot path.
 */
@Service
@Transactional
class HospitalModuleService implements HospitalModules {

    record Item(String module, boolean entitled, String mode, UUID partnerConnectionId, int version) {
    }

    private static final Set<String> MODES = Set.of(OFF, NATIVE, PARTNER);

    private final HospitalModuleRepository repo;
    private final Entitlements entitlements;
    private final List<HospitalModuleOpenRecords> openRecords;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final TenantContext tenantContext;
    private final ClinicClock clock;

    HospitalModuleService(HospitalModuleRepository repo, Entitlements entitlements, List<HospitalModuleOpenRecords> openRecords,
                          AuditService audit, ActorDirectory actors, EventPublisher events, TenantContext tenantContext, ClinicClock clock) {
        this.repo = repo;
        this.entitlements = entitlements;
        this.openRecords = openRecords;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.tenantContext = tenantContext;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public String mode(String module) {
        return repo.find(module).map(HospitalModuleRepository.Row::mode).orElse(OFF);
    }

    @Transactional(readOnly = true)
    List<Item> list() {
        Map<String, HospitalModuleRepository.Row> rows = new HashMap<>();
        repo.all().forEach(r -> rows.put(r.module(), r));
        return CODES.stream().map(m -> {
            HospitalModuleRepository.Row r = rows.get(m);
            return new Item(m, entitlements.has(HospitalModules.entitlementCode(m)), r == null ? OFF : r.mode(),
                    r == null ? null : r.partnerConnectionId(), r == null ? 0 : r.version());
        }).toList();
    }

    Item change(UUID staffId, String module, String mode, UUID partnerConnectionId, String reason) {
        if (!CODES.contains(module)) {
            throw ApiException.notFound();
        }
        if (!MODES.contains(mode)) {
            throw bad("INVALID_MODE", "Mode must be off, native or partner.");
        }
        if (reason == null || reason.isBlank()) {
            throw bad("REASON_REQUIRED", "A reason is required.");
        }
        if (PARTNER.equals(mode) && partnerConnectionId == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "partner-connection-required", "PARTNER_CONNECTION_REQUIRED",
                    "Choose the connected partner system for this module.", Map.of("code", "PARTNER_CONNECTION_REQUIRED"));
        }
        UUID connection = PARTNER.equals(mode) ? partnerConnectionId : null;
        UUID tenantId = tenantContext.current();
        if (NATIVE.equals(mode) && !entitlements.has(HospitalModules.entitlementCode(module))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "module-not-entitled", "MODULE_NOT_ENTITLED",
                    "Your plan does not include this module. See the plan page to add it.", Map.of("code", "MODULE_NOT_ENTITLED"));
        }
        HospitalModuleRepository.Row old = repo.lockOrCreate(tenantId, module);
        if (old.mode().equals(mode) && java.util.Objects.equals(old.partnerConnectionId(), connection)) {
            return new Item(module, true, mode, connection, old.version()); // same state: nothing to write, audit or publish
        }
        if (NATIVE.equals(old.mode()) && !NATIVE.equals(mode)) {
            int open = openRecords.stream().filter(p -> module.equals(p.module())).mapToInt(HospitalModuleOpenRecords::openCount).sum();
            if (open > 0) {
                throw new ApiException(HttpStatus.CONFLICT, "open-records", "OPEN_RECORDS",
                        "Close the open records of this module before it stops being the system of record.",
                        Map.of("code", "OPEN_RECORDS", "openCount", open));
            }
        }
        int version = repo.update(old.id(), mode, connection, staffId, clock.now());
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("module", module);
        before.put("mode", old.mode());
        before.put("partnerConnectionId", old.partnerConnectionId());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("module", module);
        after.put("mode", mode);
        after.put("partnerConnectionId", connection);
        after.put("reason", reason.strip());
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "organization.hospital_module.mode_changed",
                "hospital_module", old.id(), before, after);
        events.publish(tenantId, DomainEventType.HOSPITAL_MODULE_MODE_CHANGED, old.id(),
                Map.of("module", module, "oldMode", old.mode(), "newMode", mode));
        return new Item(module, true, mode, connection, version);
    }

    private static ApiException bad(String code, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation", code, detail, Map.of("code", code));
    }
}
