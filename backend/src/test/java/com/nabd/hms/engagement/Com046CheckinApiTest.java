package com.nabd.hms.engagement;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-046: the day-after check-in is scheduled once at 10:00 clinic time, skipped by the clinic's and the patient's choices, and "Not well" reaches the nurse inbox with the visit linked. */
class Com046CheckinApiTest extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Autowired CheckinService service;

    private record Clinic(SeededTenant t, UUID doctor) {
    }

    private Clinic clinic(boolean template) {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "ck" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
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
                UUID.class, tid, "Ck Patient " + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        if (consent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        return p;
    }

    private UUID completedVisit(Clinic c, UUID patient) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,'completed') RETURNING id",
                UUID.class, tid, patient, c.doctor(), tid, 1 + (int) (Math.random() * 1_000_000)));
    }

    private void completed(Clinic c, UUID entry) {
        inTenantTx(c.t().id(), () -> service.onVisitCompleted(entry));
    }

    private int checkins(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM engagement_checkins", Integer.class));
    }

    private int requests(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'checkin_feedback'", Integer.class));
    }

    @Test
    void completedVisitSchedulesOneCheckinForTomorrowTenAmAndRedeliveryAddsNone() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        UUID entry = completedVisit(c, p);
        completed(c, entry);
        completed(c, entry);
        assertThat(checkins(c)).isEqualTo(1);
        assertThat(requests(c)).isEqualTo(1);
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap(
                "SELECT k.send_at, k.request_id, k.encounter_id, r.not_before, r.subject_id, k.id FROM engagement_checkins k JOIN notification_requests r ON r.id = k.request_id"));
        Instant expected = LocalDate.now(IST).plusDays(1).atTime(10, 0).atZone(IST).toInstant();
        assertThat(((Timestamp) row.get("send_at")).toInstant()).isEqualTo(expected);
        assertThat(((Timestamp) row.get("not_before")).toInstant()).isAfterOrEqualTo(expected); // quiet hours may push it later, never earlier
        assertThat(row.get("encounter_id")).isEqualTo(entry);
        assertThat(row.get("subject_id")).isEqualTo(row.get("id"));
    }

    @Test
    void skippedWhenSwitchedOffForTheVisitTypeOrTheClinicOrTheFeedbackOptOutOrAnotherVisitIsBooked() {
        Clinic c = clinic(true);
        UUID tid = c.t().id();
        // vaccination visits disabled by the clinic
        UUID pv = patient(c, true);
        UUID ev = completedVisit(c, pv);
        inTenantTx(tid, () -> {
            jdbc.update("INSERT INTO vaccine_records (tenant_id, patient_id, queue_entry_id, recorded_by, vaccine_name, dose, route) VALUES (?,?,?,?,'Vx','1','IM')", tid, pv, ev, c.doctor());
            jdbc.update("INSERT INTO engagement_checkin_settings (tenant_id, disabled_visit_types) VALUES (?, ARRAY['vaccination'])", tid);
        });
        completed(c, ev);
        assertThat(checkins(c)).isZero();
        // an ordinary consultation is still checked in on while only vaccination is off
        UUID pg = patient(c, true);
        completed(c, completedVisit(c, pg));
        assertThat(checkins(c)).isEqualTo(1);
        // the clinic opts out entirely
        inTenantTx(tid, () -> jdbc.update("UPDATE engagement_checkin_settings SET enabled = false WHERE tenant_id = ?", tid));
        completed(c, completedVisit(c, patient(c, true)));
        assertThat(checkins(c)).isEqualTo(1);
        inTenantTx(tid, () -> jdbc.update("UPDATE engagement_checkin_settings SET enabled = true WHERE tenant_id = ?", tid));
        // the patient turned feedback messages off
        UUID po = patient(c, true);
        inTenantTx(tid, () -> jdbc.update("INSERT INTO patient_notification_preferences (tenant_id, patient_id, categories) VALUES (?,?, '{\"feedback\": false}'::jsonb)", tid, po));
        completed(c, completedVisit(c, po));
        assertThat(checkins(c)).isEqualTo(1);
        // another visit booked within 48 h
        UUID pa = patient(c, true);
        Instant start = Instant.now().plus(20, ChronoUnit.HOURS);
        inTenantTx(tid, () -> jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time) VALUES (?,?,?,?,?)",
                tid, pa, c.doctor(), Timestamp.from(start), Timestamp.from(start.plus(15, ChronoUnit.MINUTES))));
        completed(c, completedVisit(c, pa));
        assertThat(checkins(c)).isEqualTo(1);
        assertThat(requests(c)).isEqualTo(1);
    }

    @Test
    void clinicWithoutAnApprovedTemplateSendsNothing() {
        Clinic c = clinic(false);
        completed(c, completedVisit(c, patient(c, true)));
        assertThat(checkins(c)).isZero();
    }

    @Test
    void notWellOpensOneNurseInboxItemLinkedToTheVisitAndPublishesTheEvent() {
        Clinic c = clinic(true);
        UUID tid = c.t().id();
        UUID p = patient(c, true);
        UUID entry = completedVisit(c, p);
        completed(c, entry);
        // the message is only answerable once it was due: before that the press is ignored
        inTenantTx(tid, () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        assertThat(inTenantTx(tid, () -> jdbc.queryForObject("SELECT count(*) FROM clinical_inbox_items", Integer.class))).isZero();
        inTenantTx(tid, () -> jdbc.update("UPDATE engagement_checkins SET send_at = now() - interval '1 minute'"));
        inTenantTx(tid, () -> service.onButton(p, "something_else"));
        inTenantTx(tid, () -> service.onButton(p, "CHECKIN_NOT_WELL"));
        inTenantTx(tid, () -> service.onButton(p, "CHECKIN_NOT_WELL")); // a second press finds nothing open
        List<Map<String, Object>> items = inTenantTx(tid, () -> jdbc.queryForList("SELECT * FROM clinical_inbox_items"));
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("encounter_id", entry).containsEntry("patient_id", p).containsEntry("status", "open").containsEntry("conversation_ref", null);
        Map<String, Object> k = inTenantTx(tid, () -> jdbc.queryForMap("SELECT response, routed_to, responded_at FROM engagement_checkins"));
        assertThat(k).containsEntry("response", "not_well").containsEntry("routed_to", "nurse_inbox");
        assertThat(k.get("responded_at")).isNotNull();
        assertThat(inTenantTx(tid, () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'engagement.checkin.not_well.v1'", Integer.class))).isEqualTo(1);
        assertThat(inTenantTx(tid, () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'nursing.inbox_item.created.v1'", Integer.class))).isEqualTo(1);
    }

    @Test
    void goodAndTalkAreRecordedWithoutNurseRoutingAndAnotherClinicNeverSeesTheRows() {
        Clinic c = clinic(true);
        Clinic other = clinic(true);
        UUID tid = c.t().id();
        UUID good = patient(c, true);
        UUID talk = patient(c, true);
        completed(c, completedVisit(c, good));
        completed(c, completedVisit(c, talk));
        inTenantTx(tid, () -> jdbc.update("UPDATE engagement_checkins SET send_at = now() - interval '1 minute'"));
        inTenantTx(tid, () -> service.onButton(good, "CHECKIN_GOOD"));
        inTenantTx(tid, () -> service.onButton(talk, "CHECKIN_TALK"));
        assertThat(inTenantTx(tid, () -> jdbc.queryForList("SELECT response FROM engagement_checkins ORDER BY response", String.class))).containsExactly("good", "talk");
        assertThat(inTenantTx(tid, () -> jdbc.queryForObject("SELECT count(*) FROM clinical_inbox_items", Integer.class))).isZero();
        assertThat(checkins(other)).isZero();
    }
}
