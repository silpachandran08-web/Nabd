package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-049: the nightly retention pass for one clinic (the caller opens the tenant scope). Clinical records are never deleted here: a patient
 * whose clock ran out gets the PLT-048 erasure saga (48-hour notice, hold re-check, per-module steps). A row counts as anonymised only
 * after the saga finished it. A clinic-wide or patient legal hold skips the patient. Only a policy the DPO confirmed (confirmed_at) is acted on.
 */
@Service
public class RetentionService {

    @Schema(name = "RetentionPolicy")
    public record Policy(String market, String dataClass, String retentionPeriod, String floorPeriod, String action, String triggerEvent, String legalBasis,
                         boolean needsLegalCheck, boolean confirmed) {
    }

    @Schema(name = "RetentionRun")
    public record Run(Instant runAt, int deleted, int anonymised, int skippedHold, int errors, int notices) {
    }

    @Schema(name = "RetentionOverview")
    public record Overview(String market, List<Policy> policies, List<Run> lastRuns) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final ErasureService erasure;

    RetentionService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, AuditService audit, EventPublisher events, ErasureService erasure) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.erasure = erasure;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Run runFor(Instant now) {
        UUID tenant = tenantContext.current();
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        String market = clock.region(tenant);
        UUID runId = UUID.randomUUID();
        int anonymised = 0, skipped = 0, errors = 0, notices = 0;
        List<String> period = jdbc.queryForList("SELECT retention_period::text FROM retention_policies WHERE market = ? AND data_class = 'clinical_opd' "
                + "AND confirmed_at IS NOT NULL AND retention_period IS NOT NULL", String.class, market);
        if (!period.isEmpty()) {
            // Clocks are derived: last visit (or registration), plus the period. Recomputed every night.
            jdbc.update("INSERT INTO retention_clocks (tenant_id, patient_id, data_class, last_activity_at, due_at) "
                    + "SELECT p.tenant_id, p.id, 'clinical_opd', a.last_at, a.last_at + ?::interval FROM patients p "
                    + "CROSS JOIN LATERAL (SELECT COALESCE((SELECT max(q.created_at) FROM queue_entries q WHERE q.tenant_id = p.tenant_id AND q.patient_id = p.id), p.created_at) AS last_at) a "
                    + "WHERE p.tenant_id = ? AND p.status = 'active' "
                    + "ON CONFLICT (tenant_id, patient_id, data_class) DO UPDATE SET last_activity_at = EXCLUDED.last_activity_at, due_at = EXCLUDED.due_at", period.get(0), tenant);
            // The patient came back during the notice: withdraw the retention request and start the clock again.
            jdbc.update("UPDATE dsr_requests r SET status = 'rejected', closure_reason = 'activity_resumed', completed_at = ? WHERE r.tenant_id = ? AND r.erasure_origin = 'retention' "
                    + "AND r.status = 'awaiting_notice' AND EXISTS (SELECT 1 FROM retention_clocks c WHERE c.tenant_id = r.tenant_id AND c.request_id = r.id AND c.due_at > ?)",
                    Timestamp.from(at), tenant, Timestamp.from(at));
            jdbc.update("UPDATE retention_clocks SET status = 'pending', request_id = NULL, notice_sent_at = NULL WHERE tenant_id = ? AND due_at > ? AND status = 'notified'",
                    tenant, Timestamp.from(at));
            for (UUID patient : jdbc.queryForList("SELECT patient_id FROM retention_clocks WHERE tenant_id = ? AND status = 'pending' AND due_at <= ? ORDER BY due_at, patient_id LIMIT 500",
                    UUID.class, tenant, Timestamp.from(at))) {
                String outcome = erasure.scheduleRetention(patient, at);
                if (outcome.startsWith("scheduled:")) {
                    jdbc.update("UPDATE retention_clocks SET status = 'notified', request_id = ?, notice_sent_at = ?, last_error = NULL WHERE tenant_id = ? AND patient_id = ? AND data_class = 'clinical_opd'",
                            UUID.fromString(outcome.substring(10)), Timestamp.from(at), tenant, patient);
                    notices++;
                } else if ("held".equals(outcome)) {
                    skipped++;
                } else if (!"open_request".equals(outcome)) { // no_mobile / template: retried tomorrow; the code is all that is kept
                    jdbc.update("UPDATE retention_clocks SET last_error = ? WHERE tenant_id = ? AND patient_id = ? AND data_class = 'clinical_opd'", outcome, tenant, patient);
                    errors++;
                }
            }
            // A patient the saga finished is gone from the clock table; only then does it count as anonymised.
            anonymised = jdbc.update("DELETE FROM retention_clocks c USING patients p WHERE c.tenant_id = ? AND p.tenant_id = c.tenant_id AND p.id = c.patient_id AND p.status = 'erased'", tenant);
        }
        jdbc.update("INSERT INTO retention_runs (id, tenant_id, run_at, deleted, anonymised, skipped_hold, errors, notices) VALUES (?,?,?,0,?,?,?,?)", runId, tenant, Timestamp.from(at), anonymised, skipped, errors, notices);
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("anonymised", anonymised);
        counts.put("skippedHold", skipped);
        counts.put("errors", errors);
        counts.put("notices", notices);
        audit.record(tenant, "system", null, "retention job", "system", null, "retention.run", "retention_run", runId, null, counts);
        Map<String, Object> data = new LinkedHashMap<>(counts);
        data.put("runId", runId);
        data.put("runAt", at.toString());
        events.publish(tenant, DomainEventType.PATIENT_RETENTION_RUN_COMPLETED, runId, data);
        return new Run(at, 0, anonymised, skipped, errors, notices);
    }

    /** What the clinic's market keeps and for how long, with the flag that a value still needs the DPO, and the last runs. */
    @Transactional(readOnly = true)
    public Overview overview() {
        UUID tenant = tenantContext.current();
        String market = clock.region(tenant);
        List<Policy> policies = jdbc.query("SELECT market, data_class, retention_period::text, floor_period::text, action, trigger_event, legal_basis, needs_legal_check, confirmed_at IS NOT NULL "
                + "FROM retention_policies WHERE market = ? ORDER BY data_class", (rs, i) -> new Policy(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getBoolean(8), rs.getBoolean(9)), market);
        List<Run> runs = jdbc.query("SELECT run_at, deleted, anonymised, skipped_hold, errors, notices FROM retention_runs WHERE tenant_id = ? ORDER BY run_at DESC LIMIT 10",
                (rs, i) -> new Run(rs.getTimestamp(1).toInstant(), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6)), tenant);
        return new Overview(market, policies, runs);
    }
}
