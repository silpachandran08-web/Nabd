package com.nabd.hms.engagement;

import com.nabd.hms.engagement.api.RecallBookings;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-054: due recalls are messaged once (then repeated), stop when any booking lands, and fall to callback. COM-052: a cancelled follow-up reopens. */
class Com054RecallDueApiTest extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Autowired RecallDueService service;
    @Autowired RecallBookings bookings;

    private record Clinic(SeededTenant t, UUID doctor) {
    }

    private Clinic clinic(boolean template) {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "rd" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'recall_due', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, you are due for a follow-up visit. Reply to book.', 1, 'approved')
                    """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        }
        return new Clinic(t, doctor.id());
    }

    private UUID patient(Clinic c, boolean consent) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Rd Patient " + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        if (consent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        return p;
    }

    private UUID recall(Clinic c, UUID patient, int dueInDays) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO recall_orders (tenant_id, patient_id, doctor_id, source, due_date) VALUES (?,?,?,'consult',?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), LocalDate.now(IST).plusDays(dueInDays)));
    }

    private UUID appointment(Clinic c, UUID patient, Instant start, String status) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(1800)), status));
    }

    private int run(Clinic c) {
        return inTenantTx(c.t().id(), () -> service.run(c.t().id()));
    }

    private Map<String, Object> row(Clinic c, UUID id) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT status, messages_sent, booked_appointment_id, callback_after FROM recall_orders WHERE id = ?", id));
    }

    private int requests(Clinic c, UUID id) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification_requests WHERE purpose = 'recall_due' AND subject_id = ? AND status <> 'blocked'", Integer.class, id));
    }

    private int events(Clinic c, UUID id) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'engagement.recall.due.v1' AND aggregate_id = ?", Integer.class, c.t().id(), id));
    }

    @Test
    void dueRecallIsMessagedOnceAndARerunAddsNothing() {
        Clinic c = clinic(true);
        UUID r = recall(c, patient(c, true), 2);
        run(c);
        run(c);
        assertThat(requests(c, r)).isEqualTo(1);
        assertThat(events(c, r)).isEqualTo(1);
        assertThat(row(c, r)).containsEntry("status", "messaged").containsEntry("messages_sent", 1);
    }

    @Test
    void recallNotYetInsideTheLeadIsLeftAlone() {
        Clinic c = clinic(true);
        UUID r = recall(c, patient(c, true), 20);
        run(c);
        assertThat(requests(c, r)).isZero();
        assertThat(row(c, r)).containsEntry("status", "pending");
    }

    @Test
    void anyBookingNearTheDueDateStopsTheMessage() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        UUID appt = appointment(c, p, Instant.now().plusSeconds(4 * 86400), "scheduled");
        run(c);
        assertThat(requests(c, r)).isZero();
        assertThat(row(c, r)).containsEntry("status", "booked").containsEntry("booked_appointment_id", appt);
    }

    @Test
    void bookingAfterTheFirstMessageMarksBookedAndNoSecondMessageGoes() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        run(c);
        UUID appt = appointment(c, p, Instant.now().plusSeconds(2 * 86400), "scheduled");
        inTenantTx(c.t().id(), () -> bookings.appointmentBooked(c.t().id(), null, p, c.doctor(), appt, Instant.now().plusSeconds(2 * 86400)));
        assertThat(row(c, r)).containsEntry("status", "booked").containsEntry("booked_appointment_id", appt);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET last_messaged_at = now() - interval '5 days' WHERE id = ?", r));
        run(c);
        assertThat(requests(c, r)).isLessThanOrEqualTo(1);
        assertThat(row(c, r)).containsEntry("status", "booked");
    }

    @Test
    void secondMessageAfterTheRepeatGapThenCallback() {
        Clinic c = clinic(true);
        UUID r = recall(c, patient(c, true), 2);
        run(c);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET last_messaged_at = now() - interval '4 days' WHERE id = ?", r));
        run(c);
        assertThat(row(c, r)).containsEntry("messages_sent", 2);
        assertThat(events(c, r)).isEqualTo(1);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET last_messaged_at = now() - interval '4 days' WHERE id = ?", r));
        run(c);
        Map<String, Object> row = row(c, r);
        assertThat(row).containsEntry("status", "callback");
        assertThat(row.get("callback_after")).isNotNull();
    }

    @Test
    void noMessagingConsentGoesStraightToCallback() {
        Clinic c = clinic(true);
        UUID r = recall(c, patient(c, false), 2);
        run(c);
        assertThat(requests(c, r)).isZero();
        assertThat(row(c, r)).containsEntry("status", "callback");
    }

    @Test
    void dueDatePassedWithoutAMessageGoesToCallback() {
        Clinic c = clinic(true);
        UUID r = recall(c, patient(c, true), -10);
        run(c);
        assertThat(requests(c, r)).isZero();
        assertThat(row(c, r)).containsEntry("status", "callback");
    }

    @Test
    void cancelledFollowUpReopensTheRecallAndAMovedOneIsRepointed() {
        Clinic c = clinic(true);
        UUID p = patient(c, true);
        UUID r = recall(c, p, 5);
        Instant start = Instant.now().plusSeconds(5 * 86400);
        UUID a1 = appointment(c, p, start, "scheduled");
        inTenantTx(c.t().id(), () -> bookings.appointmentBooked(c.t().id(), null, p, c.doctor(), a1, start));
        assertThat(row(c, r)).containsEntry("status", "booked");
        UUID a2 = appointment(c, p, start.plusSeconds(86400), "scheduled");
        inTenantTx(c.t().id(), () -> bookings.appointmentMoved(c.t().id(), a1, a2));
        assertThat(row(c, r)).containsEntry("booked_appointment_id", a2);
        inTenantTx(c.t().id(), () -> bookings.appointmentCancelled(c.t().id(), null, a2));
        assertThat(row(c, r)).containsEntry("status", "pending").containsEntry("booked_appointment_id", null);
    }

    @Test
    void anotherTenantsRecallsAreNotTouched() {
        Clinic a = clinic(true);
        Clinic b = clinic(true);
        UUID rb = recall(b, patient(b, true), 2);
        run(a);
        assertThat(requests(b, rb)).isZero();
        assertThat(row(b, rb)).containsEntry("status", "pending");
    }

    @Test
    void noApprovedTemplateMeansNothingIsSentAndTheRecallStaysOpen() {
        Clinic c = clinic(false);
        UUID r = recall(c, patient(c, true), 2);
        run(c);
        assertThat(requests(c, r)).isZero();
        assertThat(row(c, r)).containsEntry("status", "pending");
    }
}
