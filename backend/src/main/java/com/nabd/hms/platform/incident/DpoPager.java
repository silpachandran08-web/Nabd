package com.nabd.hms.platform.incident;

import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

/**
 * PLT-051: pages the DPO when a case opens (platform.incident.opened.v1): one email to every active compliance_dpo operator, once per
 * case (the 'page' timeline entry is the dedupe, so an outbox retry or the direct call from the service never pages twice). The mail holds
 * the case reference, severity, category and the regulator due times, never patient data. A drill is marked DRILL in the subject.
 * shortcut: email is the page; no on-call tool (PagerDuty / Opsgenie) is wired. Swap {@link IncidentMailer} for that integration when devops picks one.
 */
@Component
class DpoPager implements OutboxEventHandler {

    private static final Logger log = LoggerFactory.getLogger(DpoPager.class);

    private final JdbcTemplate jdbc;
    private final IncidentMailer mailer;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;

    DpoPager(JdbcTemplate jdbc, IncidentMailer mailer, ObjectMapper mapper, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.mailer = mailer;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(txm);
    }

    @Override
    public String eventType() {
        return "platform.incident.opened.v1";
    }

    /** Runs without a transaction and without a tenant: it only reads and writes platform tables and calls SMTP. */
    @Override
    public boolean callsExternalProvider() {
        return true;
    }

    @Override
    public void handle(OutboxEvent e) throws Exception {
        page(UUID.fromString(mapper.readTree(e.payloadJson()).path("caseId").asString()));
    }

    void page(UUID caseId) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.incident_events WHERE case_id = ? AND kind = 'page')", Boolean.class, caseId))) {
            return;
        }
        var c = jdbc.queryForList("SELECT severity, category, drill, detected_at, cert_in_due_at, dpdp_due_at FROM master.incident_cases WHERE id = ?", caseId);
        if (c.isEmpty()) {
            return;
        }
        var row = c.get(0);
        boolean drill = Boolean.TRUE.equals(row.get("drill"));
        List<String> dpos = jdbc.queryForList("SELECT email::text FROM master.operators WHERE role = 'compliance_dpo' AND status = 'active' ORDER BY email", String.class);
        String subject = (drill ? "[DRILL] " : "") + "Nabd privacy incident " + row.get("severity") + ": " + row.get("category");
        String body = (drill ? "This is a drill. No regulator was or will be notified.\n\n" : "")
                + "Case " + caseId + " was opened (severity " + row.get("severity") + ", category " + row.get("category") + ").\n"
                + "Detected at: " + row.get("detected_at") + "\n"
                + "CERT-In report due: " + (row.get("cert_in_due_at") == null ? "no clock for this market yet" : row.get("cert_in_due_at")) + "\n"
                + "Data Protection Board due: " + (row.get("dpdp_due_at") == null ? "no clock for this market yet" : row.get("dpdp_due_at")) + "\n"
                + "Open the incident console in the platform console and follow the runbook (docs/security/runbooks).";
        int sent = dpos.isEmpty() ? 0 : mailer.send(dpos, subject, body);
        if (dpos.isEmpty()) {
            log.error("PLT-051 case {} has no active compliance_dpo operator to page", caseId);
        } else if (sent == 0) {
            throw new IllegalStateException("PLT-051 case " + caseId + ": no DPO page was accepted, retrying"); // the outbox retries with backoff
        }
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO master.incident_events (case_id, kind, detail) VALUES (?, 'page', ?::jsonb)",
                caseId, "{\"channel\":\"email\",\"recipients\":" + dpos.size() + ",\"sent\":" + sent + "}"));
    }
}
