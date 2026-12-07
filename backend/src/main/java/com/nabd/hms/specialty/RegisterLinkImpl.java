package com.nabd.hms.specialty;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.specialty.api.RegisterLink;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** CLN-046: the clinical module's link to the chronic registers (targets for flags, next-review roll-forward, auto-enrolment, glucose unit rule). */
@Service
@Transactional // every method reaches RegisterRepository; joins the caller's transaction (TenancyRulesTest)
class RegisterLinkImpl implements RegisterLink {

    static final String MODULE = "specialty_gp";
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private final RegisterRepository repo;
    private final SpecialtyService specialties;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ObjectMapper json;

    RegisterLinkImpl(RegisterRepository repo, SpecialtyService specialties, ClinicClock clock, AuditService audit, ActorDirectory actors, ObjectMapper json) {
        this.repo = repo;
        this.specialties = specialties;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.json = json;
    }

    @Override
    public Map<String, Object> targetsFor(UUID tenantId, UUID patientId) {
        return targetsFor(tenantId, java.util.List.of(patientId)).getOrDefault(patientId, Map.of());
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Map<String, Object>> targetsFor(UUID tenantId, Collection<UUID> patientIds) {
        Map<UUID, Map<String, Object>> out = new HashMap<>();
        if (patientIds.isEmpty()) {
            return out;
        }
        for (RegisterRepository.PatientTargets t : repo.targets(tenantId, patientIds)) {
            Map<String, Object> merged = out.computeIfAbsent(t.patientId(), k -> new LinkedHashMap<>());
            parse(t.targetsJson()).forEach(merged::putIfAbsent); // two registers setting the same key: the first condition (alphabetical) wins
        }
        out.values().removeIf(Map::isEmpty);
        return out;
    }

    Map<String, Object> parse(String targetsJson) {
        return targetsJson == null ? Map.of() : json.readValue(targetsJson, MAP);
    }

    @Override
    public void vitalsRecorded(UUID tenantId, UUID patientId) {
        repo.rollReview(tenantId, patientId, clock.clinicDate(tenantId));
    }

    @Override
    public void diagnosisRecorded(UUID tenantId, UUID patientId, String icd10Code, UUID staffId) {
        if (icd10Code == null || icd10Code.isBlank() || !specialties.entitled(MODULE)) {
            return;
        }
        String code = icd10Code.replace(".", "").trim().toUpperCase(Locale.ROOT);
        LocalDate today = clock.clinicDate(tenantId);
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElse(null); // never fail the diagnosis save for a register side effect
        for (RegisterRepository.Def d : repo.defs(tenantId)) {
            if (!d.autoEnrol() || d.codes().stream().noneMatch(code::startsWith)) {
                continue;
            }
            LocalDate next = d.reviewDays() == null ? null : today.plusDays(d.reviewDays());
            repo.insertEnrolment(tenantId, patientId, d.id(), "diagnosis", staffId, next).ifPresent(id -> {
                audit.record(tenantId, "staff", staffId, actor == null ? null : actor.name(), actor == null ? null : actor.role(), null, "register.enrolled", "register_enrolments", id, null,
                        Map.of("registerId", d.id().toString(), "source", "diagnosis"));
            });
        }
    }

    @Override
    public void requireGlucoseUnit(UUID tenantId, String unit) {
        if ("mmol_l".equals(unit) && "IN".equalsIgnoreCase(clock.region(tenantId))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unit-not-allowed", "UNIT_NOT_ALLOWED",
                    "Glucose is recorded in mg/dL for an India clinic.", Map.of("code", "UNIT_NOT_ALLOWED"));
        }
    }
}
