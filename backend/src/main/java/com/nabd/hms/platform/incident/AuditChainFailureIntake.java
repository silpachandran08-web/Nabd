package com.nabd.hms.platform.incident;

import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * PLT-051: a broken audit chain (shared.audit_chain.verify_failed.v1, raised by the nightly verify) is a privacy incident: open a case whose
 * detected_at is when the alert was raised (the outbox row's creation time), not when this handler happens to run, so the regulator clocks
 * start at detection. One open case per clinic and category; the nightly repeat does not open another.
 * Other alert sources (read-volume anomaly, support-access misuse) call {@link IncidentService#openFromAlert} the same way when their alerts exist.
 */
@Component
class AuditChainFailureIntake implements OutboxEventHandler {

    static final String CATEGORY = "audit_chain_verify_failed";

    private final IncidentService incidents;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    AuditChainFailureIntake(IncidentService incidents, JdbcTemplate jdbc, Clock clock) {
        this.clock = clock;
        this.incidents = incidents;
        this.jdbc = jdbc;
    }

    @Override
    public String eventType() {
        return "shared.audit_chain.verify_failed.v1";
    }

    @Override
    public void handle(OutboxEvent e) {
        // the outbox row can be gone (partition retention, a late retry): fall back to now and say so, never dead-letter and lose the incident
        List<java.sql.Timestamp> found = jdbc.queryForList("SELECT created_at FROM outbox_events WHERE id = ? AND tenant_id = ?", java.sql.Timestamp.class, e.id(), e.tenantId());
        Instant detected = found.isEmpty() ? clock.instant() : found.get(0).toInstant();
        incidents.openFromAlert(CATEGORY, "high", detected, e.tenantId(), "The nightly audit-chain verification found a broken chain for this clinic."
                + (found.isEmpty() ? " (detectedAtFallback=true: the detection time is when this handler ran)" : ""));
    }
}
