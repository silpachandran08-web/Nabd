package com.nabd.hms.exchange;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.PhoneNumbers;
import com.nabd.hms.common.RequestCorrelationFilter;
import com.nabd.hms.exchange.dto.ChainDirectoryDtos;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.identity.api.ChainDirectoryPeers;
import com.nabd.hms.organization.api.DataGatePort;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * IDC-054 (CONS s7 M2): a receptionist at one branch of a chain asks whether a person is already registered at a sibling branch and
 * receives demographics, the sibling's MRN and a masked phone, nothing clinical. The identity plane names the candidate records (equality
 * on keyed hashes; an opted-out Person is never named), the tenant plane (V5250) keeps only sibling clinics of the caller's own brand and
 * region, only while the brand profile is DEMOGRAPHICS, and only patients who may be shown at all (PLT-024 rules). Every lookup is audited
 * in the searching clinic (also with no match, which feeds the 30 a minute limit) and every record read is written to phi_read_log in
 * both clinics. The search values are never logged.
 */
@Service
public class ChainDirectoryService {

    /** Lookups per staff member per minute, shared with the audit rows of this endpoint only (counted in Postgres, so it holds without Valkey). */
    static final int ATTEMPTS_PER_MINUTE = 30;

    private final ChainDirectoryRepository repo;
    private final ChainDirectoryPeers peers;
    private final DataGatePort dataGate;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final ClinicClock clock;

    ChainDirectoryService(ChainDirectoryRepository repo, ChainDirectoryPeers peers, DataGatePort dataGate, ActorDirectory actors, AuditService audit,
                          EventPublisher events, ClinicClock clock) {
        this.repo = repo;
        this.peers = peers;
        this.dataGate = dataGate;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
    }

    /** Not read-only: every lookup is logged. Either {@code phone}, or {@code name} with {@code dob}. */
    @Transactional
    public ChainDirectoryDtos.Persons search(UUID tenantId, UUID staffId, String phone, String name, LocalDate dob, String ip) {
        boolean byPhone = phone != null && !phone.isBlank();
        boolean byName = name != null && !name.isBlank() && dob != null;
        if (byPhone == byName || (byPhone && (name != null && !name.isBlank() || dob != null))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-search", "Invalid search", "Search by phone, or by name together with date of birth.");
        }
        ChainDirectoryRepository.State state = repo.state(staffId);
        if (!state.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "chain-directory-off", "Group directory is off",
                    "Finding patients of other branches is switched off for this brand.", Map.of("code", "chain-directory-off"));
        }
        if (!state.verified()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "verification-required", "Verification required",
                    "Both email and mobile verification must be complete before patient data is reachable.");
        }
        dataGate.requireRealData();
        if (state.recentAttempts() >= ATTEMPTS_PER_MINUTE) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests",
                    "Too many branch lookups in a minute. Wait a minute and try again.", Map.of("retryAfterSeconds", 60));
        }
        String region = clock.region(tenantId);
        if (region == null) {
            throw ApiException.notFound();
        }
        List<ChainDirectoryPeers.Peer> found = byPhone
                ? peers.byMobile(region, PhoneNumbers.require(phone, region, "phone").replaceAll("\\D", ""))
                : peers.byNameAndDob(region, name, dob);
        List<ChainDirectoryRepository.Row> rows = found.isEmpty() ? List.of()
                : repo.read(found.stream().map(p -> new ChainDirectoryRepository.Pair(p.tenantId(), p.patientId())).toList(), staffId, ip, MDC.get(RequestCorrelationFilter.MDC_KEY));

        List<ChainDirectoryDtos.Person> items = new java.util.ArrayList<>();
        Set<UUID> persons = new LinkedHashSet<>();
        for (ChainDirectoryPeers.Peer p : found) {
            for (ChainDirectoryRepository.Row r : rows) {
                if (r.sourceTenantId().equals(p.tenantId()) && r.sourcePatientId().equals(p.patientId())) {
                    persons.add(p.personId());
                    items.add(new ChainDirectoryDtos.Person(p.personRef(), r.name(), r.dob(), r.sex(), maskPhone(r.phone()), r.branchLabel(), r.mrn()));
                }
            }
        }
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> after = new LinkedHashMap<>(); // counts only: no name, number or date of birth
        after.put("by", byPhone ? "phone" : "name_dob");
        after.put("matches", items.size());
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "exchange.chain_directory.searched", "chain_directory", null, null, after);
        for (UUID person : persons) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("region", region);
            data.put("personId", person);
            events.publish(tenantId, DomainEventType.EXCHANGE_CHAIN_DIRECTORY_LOOKED_UP, person, data);
        }
        return new ChainDirectoryDtos.Persons(items);
    }

    /** Only the last four digits survive; shorter numbers are fully hidden. */
    static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        String p = phone.replaceAll("[\\s()-]", "");
        return p.length() <= 4 ? "*".repeat(p.length()) : "*".repeat(p.length() - 4) + p.substring(p.length() - 4);
    }
}
