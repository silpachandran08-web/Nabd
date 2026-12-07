package com.nabd.hms.patient.proxy;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.organization.dpa.SimplePdf;
import com.nabd.hms.patient.api.CareRecipients;
import com.nabd.hms.patient.securelink.SecureLinkService;
import com.nabd.hms.shared.FileStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * IDC-014: dual delivery. A closed visit with an issued visit summary sends "your visit instructions are ready" to every CLINICAL
 * recipient (the patient and record-scope caregivers); a no-show of a member aged 60+ sends a missed-visit alert to the LOGISTICS
 * caregivers (not the patient). Each request is marked subject_type care_&lt;class&gt; with subject_id = the patient, so
 * NotificationService re-checks the recipient at send time (a caregiver revoked or downgraded meanwhile gets nothing). Bodies
 * carry the patient's first name only. Idempotent: one dedupe key per event and recipient.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class CareFanoutService {

    private static final Logger log = LoggerFactory.getLogger(CareFanoutService.class);

    private final JdbcTemplate jdbc;
    private final CareRecipients care;
    private final NotificationPort notifications;
    private final FileStore files;
    private final SecureLinkService links;
    private final TenantContext tenantContext;
    private final ObjectMapper json;

    CareFanoutService(JdbcTemplate jdbc, CareRecipients care, NotificationPort notifications, FileStore files, SecureLinkService links,
                      TenantContext tenantContext, ObjectMapper json) {
        this.files = files;
        this.links = links;
        this.tenantContext = tenantContext;
        this.json = json;
        this.jdbc = jdbc;
        this.care = care;
        this.notifications = notifications;
    }

    /** visit.completed.v1 (entryId): only when the doctor issued a visit summary for this visit. */
    void visitCompleted(UUID entryId) {
        UUID patient = jdbc.queryForList("SELECT patient_id FROM queue_entries WHERE id = ?", UUID.class, entryId).stream().findFirst().orElse(null);
        if (patient == null || jdbc.queryForList("SELECT 1 FROM clinical_documents WHERE queue_entry_id = ? AND doc_type = 'visit_summary' AND status = 'issued' LIMIT 1", entryId).isEmpty()) {
            return;
        }
        List<CareRecipients.Recipient> to = care.recipients(patient, CareRecipients.MessageClass.CLINICAL);
        List<String> pages = instructionLines(entryId);
        if (to.isEmpty() || pages.isEmpty() || !notifications.sendable(NotificationPurpose.SECURE_LINK, "en")) {
            // nothing the doctor wrote for the patient (or no secure-link template): the plain notice, as before
            send(NotificationPurpose.VISIT_INSTRUCTIONS, CareRecipients.MessageClass.CLINICAL, patient, to, "visit-instructions:" + entryId);
            return;
        }
        // IDC-015 renderer: the doctor's own words as a PDF in the file store, one OTP link per recipient; the body carries a first name and the link only
        UUID file = files.storeGenerated(null, "claim_pack", "application/pdf", SimplePdf.render(pages), patient, entryId);
        // shortcut: stored under the file purpose 'claim_pack' (generated documents), as InvoiceRecordItems does; add 'visit_instructions' with the next file_objects purpose migration
        Integer days = jdbc.queryForObject("SELECT secure_link_ttl_days FROM tenants WHERE id = ?", Integer.class, tenantContext.current());
        for (CareRecipients.Recipient r : to) {
            links.issueFromChat("document", file, patient, r.patientId(), Duration.ofDays(days)).ifPresent(l -> notifications.request(new NotificationRequest(
                    NotificationPurpose.SECURE_LINK, "care_clinical", patient, r.patientId(), null, null,
                    List.of(jdbc.queryForObject("SELECT split_part(name, ' ', 1) FROM patients WHERE id = ?", String.class, r.patientId()), l.url()),
                    null, null, null, "visit-instructions:" + entryId + ":" + r.patientId())));
        }
    }

    /** What the doctor typed for the patient in the issued visit summary: instructions, medicines and plan. Never the diagnosis or assessment. Empty when none was filled. */
    private List<String> instructionLines(UUID entryId) {
        String body = jdbc.queryForObject("SELECT body::text FROM clinical_documents WHERE queue_entry_id = ? AND doc_type = 'visit_summary' AND status = 'issued' ORDER BY issued_at DESC LIMIT 1", String.class, entryId);
        JsonNode d = json.readTree(body);
        List<String> out = new ArrayList<>();
        out.add(jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenantContext.current()));
        out.add("Visit instructions");
        out.add("");
        boolean any = false;
        for (String[] f : new String[][]{{"patientInstructions", "Instructions"}, {"medicines", "Medicines"}, {"plan", "Plan"}}) {
            String v = d.path(f[0]).asString("").strip();
            if (!v.isEmpty()) {
                any = true;
                out.add(f[1] + ":");
                out.addAll(List.of(v.split("\\R"))); // SimplePdf wraps long lines
                out.add("");
            }
        }
        return any ? out : List.of();
    }

    /** specialty.session.completed.v1 (sessionId, CLN-048): the clinic's own post-care text for the procedure, as a PDF behind an OTP secure link, to the patient and record-scope caregivers. Nothing is written by us: no text, no message. */
    void procedurePostCare(UUID sessionId) {
        List<java.util.Map<String, Object>> rows = jdbc.queryForList("SELECT s.patient_id, s.queue_entry_id, c.name, c.post_care FROM procedure_sessions s JOIN procedure_catalogue c ON c.id = s.procedure_id AND c.tenant_id = s.tenant_id WHERE s.id = ?", sessionId);
        if (rows.isEmpty() || rows.get(0).get("post_care") == null || rows.get(0).get("post_care").toString().isBlank()) {
            return;
        }
        if (!jdbc.queryForList("SELECT 1 FROM notification_requests WHERE dedupe_key LIKE ? LIMIT 1", "procedure-post-care:" + sessionId + ":%").isEmpty()) {
            return; // redelivered: no second file or link
        }
        UUID patient = (UUID) rows.get(0).get("patient_id");
        List<CareRecipients.Recipient> to = care.recipients(patient, CareRecipients.MessageClass.CLINICAL);
        if (to.isEmpty() || !notifications.sendable(NotificationPurpose.SECURE_LINK, "en")) {
            log.info("procedure post-care skipped: no recipient or no approved secure_link template"); // log-phi-ok: fixed text
            return;
        }
        List<String> pages = new ArrayList<>();
        pages.add(jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenantContext.current()));
        pages.add("Post-care instructions: " + rows.get(0).get("name"));
        pages.add("");
        pages.addAll(List.of(rows.get(0).get("post_care").toString().strip().split("\\R"))); // the clinic's wording as written; SimplePdf wraps long lines
        UUID file = files.storeGenerated(null, "claim_pack", "application/pdf", SimplePdf.render(pages), patient, (UUID) rows.get(0).get("queue_entry_id"));
        Integer days = jdbc.queryForObject("SELECT secure_link_ttl_days FROM tenants WHERE id = ?", Integer.class, tenantContext.current());
        for (CareRecipients.Recipient r : to) {
            links.issueFromChat("document", file, patient, r.patientId(), Duration.ofDays(days)).ifPresent(l -> notifications.request(new NotificationRequest(
                    NotificationPurpose.SECURE_LINK, "care_clinical", patient, r.patientId(), null, null,
                    List.of(jdbc.queryForObject("SELECT split_part(name, ' ', 1) FROM patients WHERE id = ?", String.class, r.patientId()), l.url()),
                    null, null, null, "procedure-post-care:" + sessionId + ":" + r.patientId())));
        }
    }

    /** scheduling.appointment.no_show.v1 (appointmentId): caregivers of an elderly member only. */
    void noShow(UUID appointmentId) {
        UUID patient = jdbc.queryForList("SELECT patient_id FROM appointments WHERE id = ?", UUID.class, appointmentId).stream().findFirst().orElse(null);
        if (patient == null || !care.elderly(patient)) {
            return;
        }
        send(NotificationPurpose.MISSED_VISIT_ALERT, CareRecipients.MessageClass.LOGISTICS, patient,
                care.recipients(patient, CareRecipients.MessageClass.LOGISTICS).stream().filter(r -> !"self".equals(r.relation())).toList(),
                "missed-visit:" + appointmentId);
    }

    private void send(NotificationPurpose purpose, CareRecipients.MessageClass c, UUID patient, List<CareRecipients.Recipient> to, String key) {
        if (to.isEmpty()) {
            return;
        }
        if (!notifications.sendable(purpose, "en")) { // no approved template in this clinic: nothing to send, retrying will not help
            log.info("care fan-out {} skipped: no approved template", purpose.code()); // log-phi-ok: purpose enum code
            return;
        }
        String firstName = jdbc.queryForObject("SELECT split_part(name, ' ', 1) FROM patients WHERE id = ?", String.class, patient);
        for (CareRecipients.Recipient r : to) {
            notifications.request(new NotificationRequest(purpose, "care_" + c.wire(), patient, r.patientId(), null, null, List.of(firstName),
                    null, null, null, key + ":" + r.patientId()));
        }
    }
}
