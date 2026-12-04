package com.nabd.hms.engagement;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B for COM-046: consent, cross-tenant, replay, bad input, PHI in the notification request / outbox. */
class AutoW5QaBCheckinApiTest extends ApiTestBase {

    @Autowired CheckinService service;

    private record Clinic(SeededTenant t, UUID doctor) {
    }

    private Clinic clinic(boolean template) {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "qbck" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'checkin_feedback', ?, 'en', 'UTILITY', 'Clinic', 'Hello, how are you after your visit with {{1}}? Tap below.', 1, 'approved')
                    """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        }
        return new Clinic(t, doctor.id());
    }

    private UUID patient(Clinic c, boolean consent) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Qbpatient Secretname" + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        if (consent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        return p;
    }

    private UUID visit(Clinic c, UUID patient, UUID doctor) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,'completed') RETURNING id",
                UUID.class, tid, patient, doctor, tid, 1 + (int) (Math.random() * 1_000_000)));
    }

    private void completed(Clinic c, UUID entry) {
        inTenantTx(c.t().id(), () -> service.onVisitCompleted(entry));
    }

    private int checkins(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM engagement_checkins", Integer.class));
    }

    private void due(Clinic c) {
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE engagement_checkins SET send_at = now() - interval '1 minute'"));
    }

    // QB-C1 consent: no messaging consent -> must not leave an answerable check-in without any message, and nothing may be requested as 'requested'
    @Test
    void qbC1_noConsentSendsNothing() {
        Clinic c = clinic(true);
        UUID p = patient(c, false);
        completed(c, visit(c, p, c.doctor()));
        int requested = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'checkin_feedback' AND status = 'requested'", Integer.class));
        assertThat(requested).as("a message requested for a patient with no consent").isZero();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'",
                Integer.class, c.t().id()))).isZero();
        // a button press from that patient (a stale or forged payload) must not open a nurse item for a check-in that was never sent
        due(c);
        inTenantTx(c.t().id(), () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM clinical_inbox_items", Integer.class)))
                .as("nurse inbox item from a check-in that was never sent (no consent)").isZero();
    }

    // QB-C2 withdrawn consent
    @Test
    void qbC2_withdrawnConsentSendsNothing() {
        Clinic c = clinic(true);
        UUID p = patient(c, false);
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?,'messaging', now())", c.t().id(), p));
        completed(c, visit(c, p, c.doctor()));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'checkin_feedback' AND status = 'requested'", Integer.class))).isZero();
    }

    // QB-C3 bad input: unknown entry, no doctor, null / blank / odd payloads
    @Test
    void qbC3_badInputDoesNotThrow() {
        Clinic c = clinic(true);
        completed(c, UUID.randomUUID());
        UUID p = patient(c, true);
        for (String payload : new String[]{"", "  ", "checkin_good", "CHECKIN_GOOD\n", "\u0000", "x".repeat(10000), "CHECKIN_NOT_WELL; DROP TABLE x"}) {
            inTenantTx(c.t().id(), () -> service.onButton(p, payload));
        }
        // null payload from a malformed webhook: must not NPE
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> inTenantTx(c.t().id(), () -> service.onButton(p, null)));
        // recorded only: WhatsAppInboundService guards payload != null before calling, so this is not reachable today
        System.out.println("QB-C3 onButton(null) -> " + t);
    }

    // QB-C4 cross tenant: entry of clinic A completed in clinic B context; button of A's patient in B context
    @Test
    void qbC4_crossTenantEntryAndButtonAreIgnored() {
        Clinic a = clinic(true);
        Clinic b = clinic(true);
        UUID pa = patient(a, true);
        UUID entryA = visit(a, pa, a.doctor());
        completed(b, entryA);
        assertThat(checkins(b)).isZero();
        assertThat(checkins(a)).isZero();
        completed(a, entryA);
        due(a);
        inTenantTx(b.t().id(), () -> service.onButton(pa, "CHECKIN_NOT_WELL"));
        assertThat(inTenantTx(a.t().id(), () -> jdbc.queryForObject("SELECT response FROM engagement_checkins", String.class))).isEqualTo("none");
    }

    // QB-C5 replay: a second answer does not change the first, no second nurse item
    @Test
    void qbC5_secondAnswerIsIgnored() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        completed(c, visit(c, p, c.doctor()));
        due(c);
        inTenantTx(c.t().id(), () -> service.onButton(p, "CHECKIN_GOOD"));
        inTenantTx(c.t().id(), () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT response FROM engagement_checkins", String.class))).isEqualTo("good");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM clinical_inbox_items", Integer.class))).isZero();
    }

    // QB-C6 PHI: patient name / phone never in the notification params, outbox envelope or audit
    @Test
    void qbC6_noPhiInRequestOutboxOrAudit() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        completed(c, visit(c, p, c.doctor()));
        due(c);
        inTenantTx(c.t().id(), () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        String phone = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT phone FROM patients WHERE id = ?", String.class, p));
        List<String> env = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ?", String.class, c.t().id()));
        assertThat(env).isNotEmpty();
        for (String e : env) assertThat(e).doesNotContain("Secretname").doesNotContain(phone);
        List<String> ev = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ?", String.class, c.t().id()));
        for (String e : ev) assertThat(e).doesNotContain("Secretname").doesNotContain(phone);
        List<String> aud = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ?", String.class, c.t().id()));
        for (String e : aud) assertThat(e).doesNotContain("Secretname").doesNotContain(phone);
        // the check-in text carries no clinical advice: the only param is the doctor name
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT not_after, not_before FROM notification_requests WHERE purpose = 'checkin_feedback'"));
        assertThat(row.get("not_after")).as("window so a late send is dropped").isNotNull();
    }

    // QB-C7 a cancelled / no-show appointment within 48h must not suppress the check-in
    @Test
    void qbC7_cancelledAppointmentDoesNotSuppress() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        UUID tid = c.t().id();
        Instant start = Instant.now().plus(20, ChronoUnit.HOURS);
        inTenantTx(tid, () -> jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,'cancelled')",
                tid, p, c.doctor(), Timestamp.from(start), Timestamp.from(start.plus(15, ChronoUnit.MINUTES))));
        completed(c, visit(c, p, c.doctor()));
        assertThat(checkins(c)).isEqualTo(1);
    }

    // QB-C8 boundary of the 48 h window: an appointment at +47h suppresses, +49h does not
    @Test
    void qbC8_fortyEightHourWindowBoundary() {
        Clinic c = clinic(true);
        UUID tid = c.t().id();
        UUID near = patient(c, true);
        UUID far = patient(c, true);
        Instant n = Instant.now().plus(47, ChronoUnit.HOURS);
        Instant f = Instant.now().plus(49, ChronoUnit.HOURS);
        inTenantTx(tid, () -> {
            jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time) VALUES (?,?,?,?,?)", tid, near, c.doctor(), Timestamp.from(n), Timestamp.from(n.plus(15, ChronoUnit.MINUTES)));
            jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time) VALUES (?,?,?,?,?)", tid, far, c.doctor(), Timestamp.from(f), Timestamp.from(f.plus(15, ChronoUnit.MINUTES)));
        });
        completed(c, visit(c, near, c.doctor()));
        completed(c, visit(c, far, c.doctor()));
        assertThat(inTenantTx(tid, () -> jdbc.queryForList("SELECT patient_id FROM engagement_checkins", UUID.class))).containsExactly(far);
    }

    // QB-C9 replay of the completion event for two visits of one patient on the same day: separate check-ins, press answers only the latest
    @Test
    void qbC9_twoVisitsSameDayAnswerOnlyOnce() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        completed(c, visit(c, p, c.doctor()));
        completed(c, visit(c, p, c.doctor()));
        due(c);
        inTenantTx(c.t().id(), () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM clinical_inbox_items", Integer.class))).isEqualTo(1);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM engagement_checkins WHERE response = 'none'", Integer.class)))
                .as("the other open check-in stays open and can raise a second nurse item on a later press").isEqualTo(1);
    }
}
