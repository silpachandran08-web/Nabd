package com.nabd.hms.exchange;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.exchange.LabExchangeRepository.Report;
import com.nabd.hms.exchange.LabExchangeRepository.Submission;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.exchange.internal.hie.HieTransport.Ack;
import com.nabd.hms.exchange.internal.hie.HieTransport.Message;
import com.nabd.hms.exchange.internal.hie.Hl7Oru;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.exchange.reader.ClinicalRecordReader.LabRow;
import com.nabd.hms.exchange.reader.ClinicalRecordReader.Snapshot;
import com.nabd.hms.exchange.reader.ClinicalRecordReader.Tied;
import com.nabd.hms.identity.api.HealthIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-051: a released, non-sensitive lab report goes to the health exchanges the clinic is connected to. ABDM (India): the report becomes a care context
 * (reference = the lab order's encounter, so the consent-scoped adapter's {@code careContexts} filter selects it) which the worker links at the HIE-CM; the
 * DiagnosticReport bundle itself is built on the patient's consent request by IDC-044/056 from the same mapper. NABIDH / Malaffi / the Saudi exchange: an HL7 v2 ORU^R01 sent by the worker.
 * A corrected report (version 2 and up) is a new submission marked amended. A patient in hie_opt_outs gets no submission at all and the skip is audited.
 *
 * <p>Order: {@link #enqueue} on the release event (inside the event's tenant transaction); the job then calls {@link #runTenant}: claim (short transaction),
 * prepare (short transaction), send (NO transaction), record (short transaction). A failed send goes back with an exponential backoff and is dead after
 * {@link #MAX_ATTEMPTS}. Never logs a message body, a name or an identifier.
 */
@Service
class LabExchangeService {

    static final int MAX_ATTEMPTS = 6;
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final Duration BACKOFF = Duration.ofMinutes(1);
    private static final Duration BACKOFF_CAP = Duration.ofHours(1);
    private static final int BATCH = 50;
    private static final Logger log = LoggerFactory.getLogger(LabExchangeService.class);

    private final LabExchangeRepository repo;
    private final JdbcTemplate jdbc;
    private final ClinicalRecordReader reader;
    private final HealthIds healthIds;
    private final TenantContext tenantContext;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final AuditService audit;
    private final HieTransport transport;

    LabExchangeService(LabExchangeRepository repo, JdbcTemplate jdbc, ClinicalRecordReader reader, HealthIds healthIds, TenantContext tenantContext,
                       TenantScope tenantScope, ClinicClock clock, AuditService audit, HieTransport transport) {
        this.repo = repo;
        this.jdbc = jdbc;
        this.reader = reader;
        this.healthIds = healthIds;
        this.tenantContext = tenantContext;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.audit = audit;
        this.transport = transport;
    }

    /** Idempotent: a redelivered event adds nothing. Runs inside the caller's tenant transaction. */
    @Transactional
    void enqueue(UUID reportId) {
        UUID tenant = tenantContext.current();
        Report r = repo.report(tenant, reportId).orElse(null);
        if (r == null || !"released".equals(r.status())) return;
        List<String[]> targets = new ArrayList<>();
        if (healthIds.abdmEnabled() && healthIds.facilityHfrId().isPresent() && healthIds.ofPatient(r.patientId()).abhaNumber() != null) {
            targets.add(new String[]{"abdm", null});
        }
        targets.addAll(repo.connections(tenant));
        if (targets.isEmpty()) return;
        String skip = repo.optedOut(tenant, r.patientId()) ? "hie-opt-out" : r.sensitive() || labelled(tenant, r) ? "sensitive" : null;
        Instant now = clock.now();
        for (String[] t : targets) {
            boolean abdm = "abdm".equals(t[0]);
            boolean added = repo.insert(tenant, r, t[0], skip == null ? "pending" : "skipped", abdm ? r.careContext().toString() : null, skip, now);
            if (added && skip != null) auditSkip(tenant, r.id(), t[0], skip);
        }
    }

    /** IDC-028: a result that carries a sensitivity label (HIV, mental health ...) is never shared by this path, whatever the report flag says. */
    private boolean labelled(UUID tenant, Report r) {
        return snapshot(tenant, r.patientId()).map(s -> results(s, r.orderId()).stream().anyMatch(l -> !l.value().result().sensitivity().isEmpty())).orElse(true);
    }

    private Optional<Snapshot> snapshot(UUID tenant, UUID patientId) {
        return reader.read(jdbc, tenant, patientId, Set.of("labs"), null, null);
    }

    private static List<Tied<LabRow>> results(Snapshot s, UUID orderId) {
        return s.labResults().stream().filter(l -> orderId.equals(l.value().orderId())).toList();
    }

    /** One pass for one tenant: not itself transactional, the send must not hold a connection. Returns how many submissions were acknowledged. */
    int runTenant(UUID tenant) {
        Instant now = clock.now();
        List<Submission> due = tenantScope.run(tenant, () -> repo.claim(tenant, now, now.plus(LEASE), MAX_ATTEMPTS, BATCH));
        int sent = 0;
        for (Submission s : due) {
            try {
                Message m = tenantScope.run(tenant, () -> prepare(tenant, s));
                if (m == null) continue; // skipped
                Ack ack;
                try {
                    ack = transport.send(m);
                } catch (RuntimeException e) {
                    ack = Ack.failed("transport-error-" + e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
                Ack result = ack;
                if (tenantScope.run(tenant, () -> record(tenant, s, m, result))) sent++;
            } catch (RuntimeException e) {
                log.warn("lab exchange submission {} not processed ({}); it is retried after its lease", s.id(), e.getClass().getSimpleName()); // log-phi-ok: ids and exception class only
            }
        }
        return sent;
    }

    /** The message for one claimed submission, or null when it is skipped (opt-out since queueing, superseded, nothing shareable). */
    @Transactional // joins the TenantScope transaction the caller opened; the marker keeps the repository call provably inside one
    Message prepare(UUID tenant, Submission s) {
        Instant now = clock.now();
        if (repo.optedOut(tenant, s.patientId())) return skip(tenant, s, "hie-opt-out", now);
        Report r = repo.report(tenant, s.reportId()).orElse(null);
        if (r == null || !"released".equals(r.status())) return skip(tenant, s, "superseded", now);
        Snapshot snap = snapshot(tenant, s.patientId()).orElse(null);
        List<Tied<LabRow>> rows = snap == null ? List.of() : results(snap, r.orderId());
        if (rows.isEmpty()) return skip(tenant, s, "no-results", now);
        if (r.sensitive() || rows.stream().anyMatch(l -> !l.value().result().sensitivity().isEmpty())) return skip(tenant, s, "sensitive", now);
        boolean amended = s.reportVersion() > 1;
        if ("abdm".equals(s.target())) {
            HealthIds.PatientIds ids = healthIds.ofPatient(s.patientId());
            String hfr = healthIds.facilityHfrId().orElse(null);
            if (ids.abhaNumber() == null || hfr == null) return skip(tenant, s, "no-abha", now);
            ObjectNode body = JsonNodeFactory.instance.objectNode();
            ObjectNode cc = body.putObject("careContext");
            cc.put("referenceNumber", s.externalRef()).put("display", "Laboratory report").put("status", amended ? "amended" : "final").put("reportVersion", s.reportVersion());
            cc.putArray("hiTypes").add("DiagnosticReport");
            body.put("hfrId", hfr).put("abhaNumber", ids.abhaNumber());
            if (ids.abhaAddress() != null) body.put("abhaAddress", ids.abhaAddress());
            return new Message(tenant, "abdm", "application/json", s.externalRef(), body.toString());
        }
        if (s.facilityCode() == null) return skip(tenant, s, "not-connected", now);
        String control = s.id().toString();
        String hl7 = Hl7Oru.build(new Hl7Oru.Input(s.facilityCode(), s.target().toUpperCase(java.util.Locale.ROOT), control, now, snap.patient(), r.id(),
                "Laboratory report v" + s.reportVersion(), snap.labReports().stream().filter(x -> x.value().id().equals(r.id())).map(x -> x.value().releasedAt()).findFirst().orElse(now),
                amended, rows.stream().map(x -> x.value().result()).toList()));
        return new Message(tenant, s.target(), "x-application/hl7-v2+er7", control, hl7);
    }

    @Transactional
    Message skip(UUID tenant, Submission s, String reason, Instant now) {
        repo.markSkipped(tenant, s.id(), reason, now);
        auditSkip(tenant, s.reportId(), s.target(), reason);
        return null;
    }

    /** true when acknowledged. */
    @Transactional
    boolean record(UUID tenant, Submission s, Message m, Ack ack) {
        Instant now = clock.now();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("reportId", s.reportId());
        after.put("target", s.target());
        after.put("reportVersion", s.reportVersion());
        after.put("attempts", s.attempts());
        if (ack.accepted()) {
            repo.markSent(tenant, s.id(), ack.reference() != null ? ack.reference() : "abdm".equals(s.target()) ? null : m.controlId(), now);
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.lab_submission_sent", "lab_exchange_submission", s.id(), null, after);
            return true;
        }
        boolean dead = s.attempts() >= MAX_ATTEMPTS;
        long minutes = Math.min(BACKOFF_CAP.toMinutes(), BACKOFF.toMinutes() << Math.min(20, Math.max(0, s.attempts() - 1)));
        String error = ack.error() == null ? "not-acknowledged" : ack.error().length() > 80 ? ack.error().substring(0, 80) : ack.error();
        repo.markFailed(tenant, s.id(), error, now.plus(Duration.ofMinutes(minutes)), dead, now);
        if (dead) {
            after.put("error", error);
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.lab_submission_dead", "lab_exchange_submission", s.id(), null, after);
        }
        return false;
    }

    private void auditSkip(UUID tenant, UUID reportId, String target, String reason) {
        audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.lab_submission_skipped", "lab_report", reportId, null,
                Map.of("target", target, "reason", reason));
    }
}
