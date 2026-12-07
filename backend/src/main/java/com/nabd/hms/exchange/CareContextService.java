package com.nabd.hms.exchange;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.common.VisitCompletedListener;
import com.nabd.hms.exchange.CareContextRepository.Claimed;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.exchange.internal.hie.HieTransport.Ack;
import com.nabd.hms.exchange.internal.hie.HieTransport.Message;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.queue.api.VisitEncounters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-057 ABDM M2, HIP side: when a visit closes (visit.completed.v1, through {@link VisitCompletedListener}) for a patient with a verified ABHA in a clinic
 * whose ABDM switch is on and whose facility id is verified, the visit becomes a care context (reference = the encounter id, display "OPD visit &lt;date&gt;,
 * &lt;facility&gt;") that the worker links at the gateway. Anything else sends nothing (no ABDM, no ABHA) or is recorded as skipped (the patient opted out of
 * health-information exchange). The send goes through {@link HieTransport} (the provider-agnostic door: the gateway adapter is whatever implements it), outside any
 * DB transaction, with an exponential backoff for 24 hours; after that the row is dead and an audit alert is written.
 * Never logs a body, a name or an identifier.
 */
@Service
class CareContextService implements VisitCompletedListener {

    static final Duration WINDOW = Duration.ofHours(24);
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final long BACKOFF_MINUTES = 1;
    private static final long BACKOFF_CAP_MINUTES = 60;
    private static final int BATCH = 50;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final Logger log = LoggerFactory.getLogger(CareContextService.class);

    private final CareContextRepository repo;
    private final LabExchangeRepository optOuts;
    private final JdbcTemplate jdbc;
    private final VisitEncounters visits;
    private final HealthIds healthIds;
    private final TenantContext tenantContext;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final HieTransport transport;
    private final ObjectMapper json;

    CareContextService(CareContextRepository repo, LabExchangeRepository optOuts, JdbcTemplate jdbc, VisitEncounters visits, HealthIds healthIds, TenantContext tenantContext,
                       TenantScope tenantScope, ClinicClock clock, AuditService audit, EventPublisher events, HieTransport transport, ObjectMapper json) {
        this.repo = repo;
        this.optOuts = optOuts;
        this.jdbc = jdbc;
        this.visits = visits;
        this.healthIds = healthIds;
        this.tenantContext = tenantContext;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.transport = transport;
        this.json = json;
    }

    /** Idempotent (one row per encounter). Runs inside the closing visit's tenant transaction. */
    @Override
    @Transactional
    public void onVisitCompleted(UUID entryId) {
        UUID tenant = tenantContext.current();
        if (!healthIds.abdmEnabled() || healthIds.facilityHfrId().isEmpty()) {
            return;
        }
        VisitEncounters.Encounter e = visits.forVisit(entryId).orElse(null);
        if (e == null || !"completed".equals(e.status())) {
            return;
        }
        HealthIds.PatientIds ids = healthIds.ofPatient(e.patientId());
        if (ids.abhaNumber() == null && ids.abhaAddress() == null) {
            return;
        }
        String facility = jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenant);
        String display = "OPD visit " + DAY.format(clock.clinicDate(tenant, e.startedAt())) + ", " + facility;
        if (display.length() > 300) {
            display = display.substring(0, 300);
        }
        boolean out = optOuts.optedOut(tenant, e.patientId());
        boolean added = repo.insert(tenant, e.patientId(), e.encounterId(), display, ids.abhaAddress() == null ? null : sha256(tenant + "|" + ids.abhaAddress()),
                out ? "skipped" : "pending", out ? "hie-opt-out" : null, clock.now());
        if (added && out) {
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.care_context_skipped", "encounter", e.encounterId(), null, Map.of("reason", "hie-opt-out"));
        }
    }

    /** One pass for one tenant: not itself transactional, the send must not hold a connection. Returns how many care contexts were acknowledged. */
    int runTenant(UUID tenant) {
        Instant now = clock.now();
        List<Claimed> due = tenantScope.run(tenant, () -> {
            expireOld(tenant, now);
            return repo.claim(tenant, now, now.plus(LEASE), BATCH);
        });
        int linked = 0;
        for (Claimed c : due) {
            try {
                Message m = tenantScope.run(tenant, () -> prepare(tenant, c));
                if (m == null) continue; // skipped
                Ack ack;
                try {
                    ack = transport.send(m);
                } catch (RuntimeException e) {
                    ack = Ack.failed("transport-error-" + e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
                Ack result = ack;
                if (tenantScope.run(tenant, () -> record(tenant, c, result))) linked++;
            } catch (RuntimeException e) {
                log.warn("care context {} not processed ({}); it is retried after its lease", c.id(), e.getClass().getSimpleName()); // log-phi-ok: ids and exception class only
            }
        }
        return linked;
    }

    @Transactional
    void expireOld(UUID tenant, Instant now) {
        for (UUID id : repo.expire(tenant, now, now.minus(WINDOW))) {
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.care_context_dead", "abdm_care_context", id, null, Map.of("reason", "gateway-24h"));
        }
    }

    /** The link message for one claimed care context, or null when it is skipped (opt-out since queueing, ABDM switched off, no ABHA any more). */
    @Transactional
    Message prepare(UUID tenant, Claimed c) {
        Instant now = clock.now();
        if (optOuts.optedOut(tenant, c.patientId())) return skip(tenant, c, "hie-opt-out", now);
        String hfr = healthIds.facilityHfrId().orElse(null);
        HealthIds.PatientIds ids = healthIds.ofPatient(c.patientId());
        if (!healthIds.abdmEnabled() || hfr == null) return skip(tenant, c, "abdm-off", now);
        if (ids.abhaNumber() == null && ids.abhaAddress() == null) return skip(tenant, c, "no-abha", now);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("operation", "link");
        body.put("hfrId", hfr);
        if (ids.abhaNumber() != null) body.put("abhaNumber", ids.abhaNumber());
        if (ids.abhaAddress() != null) body.put("abhaAddress", ids.abhaAddress());
        body.put("careContext", Map.of("referenceNumber", c.reference(), "display", c.display(), "hiTypes", List.of("OPConsultation")));
        return new Message(tenant, "abdm", "application/json", c.reference(), json.writeValueAsString(body));
    }

    @Transactional
    Message skip(UUID tenant, Claimed c, String reason, Instant now) {
        repo.markSkipped(tenant, c.id(), reason, now);
        audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.care_context_skipped", "encounter", c.encounterId(), null, Map.of("reason", reason));
        return null;
    }

    /** true when acknowledged. */
    @Transactional
    boolean record(UUID tenant, Claimed c, Ack ack) {
        Instant now = clock.now();
        if (ack.accepted()) {
            repo.markLinked(tenant, c.id(), now);
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.care_context_linked", "encounter", c.encounterId(), null, Map.of("attempts", c.attempts()));
            events.publish(tenant, DomainEventType.IDENTITY_ABDM_CARE_CONTEXT_LINKED, c.id(), Map.of("encounterId", c.encounterId()));
            return true;
        }
        long minutes = Math.min(BACKOFF_CAP_MINUTES, BACKOFF_MINUTES << Math.min(20, Math.max(0, c.attempts() - 1)));
        String error = ack.error() == null ? "not-acknowledged" : ack.error().length() > 80 ? ack.error().substring(0, 80) : ack.error();
        repo.markFailed(tenant, c.id(), error, now.plus(Duration.ofMinutes(minutes)), now);
        return false;
    }

    /** The owner's card: how many care contexts are linked, waiting, dead and skipped, and when the last one was linked. */
    @Transactional(readOnly = true)
    CareContextRepository.Summary summary() {
        return repo.summary(tenantContext.current());
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
