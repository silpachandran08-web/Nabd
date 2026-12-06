package com.nabd.hms.engagement;

import com.nabd.hms.engagement.api.RecallBookings;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 12 QA-A, COM-054/COM-052 independent checks (RC-nn in kanban/sprint-kit/reports/auto-w12-qa-a-testcases.md). */
class S12QaCom054RecallTest extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Autowired RecallDueService service;
    @Autowired RecallBookings bookings;

    private record Clinic(SeededTenant t, UUID doctor, UUID otherDoctor) {
    }

    private static String n() {
        return String.format("%08d", System.nanoTime() % 100_000_000);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        UUID role = seedFullAccessRole(t.id());
        SeededStaff d1 = seedStaff(t, role, "qa1" + n() + "@q.com", "+9193" + n(), false);
        SeededStaff d2 = seedStaff(t, role, "qa2" + n() + "@q.com", "+9194" + n(), false);
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'recall_due', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, you are due for a follow-up visit.', 1, 'approved')
                """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        return new Clinic(t, d1.id(), d2.id());
    }

    private UUID patient(Clinic c, boolean consent) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Qa Pat " + n(), "+9190" + n()));
        if (consent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        return p;
    }

    private UUID recall(Clinic c, UUID p, int dueInDays) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO recall_orders (tenant_id, patient_id, doctor_id, source, due_date) VALUES (?,?,?,'consult',?) RETURNING id",
                UUID.class, tid, p, c.doctor(), LocalDate.now(IST).plusDays(dueInDays)));
    }

    private UUID appt(Clinic c, UUID p, UUID doctor, Instant start, String status) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tid, p, doctor, Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)), status));
    }

    private int run(Clinic c) {
        return inTenantTx(c.t().id(), () -> service.run(c.t().id()));
    }

    private Map<String, Object> row(Clinic c, UUID id) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT status, messages_sent, booked_appointment_id, callback_after FROM recall_orders WHERE id = ?", id));
    }

    private int requests(Clinic c, UUID id, String status) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification_requests WHERE purpose = 'recall_due' AND subject_id = ? AND status = ?", Integer.class, id, status));
    }

    private int audits(Clinic c, UUID id, String action) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action = ?", Integer.class, c.t().id(), id, action));
    }

    private Instant in(int days) {
        return Instant.now().plusSeconds(days * 86400L);
    }

    @Test
    void rc02_03_04_onlyALiveBookingWithTheSameDoctorInsideTheWindowStopsTheMessage() {
        Clinic c = clinic();
        UUID p2 = patient(c, true), p3 = patient(c, true), p4 = patient(c, true);
        UUID r2 = recall(c, p2, 2), r3 = recall(c, p3, 2), r4 = recall(c, p4, 2);
        appt(c, p2, c.otherDoctor(), in(2), "scheduled");   // RC-02 another doctor
        appt(c, p3, c.doctor(), in(2), "cancelled");        // RC-03 cancelled
        appt(c, p3, c.doctor(), in(2), "no_show");          // RC-03 no-show
        appt(c, p4, c.doctor(), in(2 + 9), "scheduled");    // RC-04 9 days after the due date
        run(c);
        assertThat(row(c, r2)).containsEntry("status", "messaged");
        assertThat(row(c, r3)).containsEntry("status", "messaged");
        assertThat(row(c, r4)).containsEntry("status", "messaged");
    }

    @Test
    void rc05_bookingEventAfterTheFirstMessageCancelsTheWaitingReminderAndNoSecondGoes() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        run(c);
        assertThat(requests(c, r, "requested")).isEqualTo(1);
        UUID a = appt(c, p, c.doctor(), in(3), "scheduled");
        inTenantTx(c.t().id(), () -> bookings.appointmentBooked(c.t().id(), null, p, c.doctor(), a, in(3)));
        assertThat(row(c, r)).containsEntry("status", "booked");
        assertThat(requests(c, r, "requested")).as("pending reminder voided").isZero();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET last_messaged_at = now() - interval '9 days' WHERE id = ?", r));
        run(c);
        assertThat(requests(c, r, "requested") + requests(c, r, "dispatched")).isZero();
        assertThat(row(c, r)).containsEntry("status", "booked");
    }

    @Test
    void rc06_optOutOfRecallsGoesToCallbackWithoutAMessage() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO patient_notification_preferences (tenant_id, patient_id, categories) VALUES (?,?, '{\"recalls\": false}'::jsonb)",
                c.t().id(), p));
        run(c);
        assertThat(requests(c, r, "requested") + requests(c, r, "blocked")).isZero();
        assertThat(row(c, r)).containsEntry("status", "callback");
        assertThat(row(c, r).get("callback_after")).isNotNull();
    }

    @Test
    void rc07_noConsentGoesToCallbackAndNoRequestIsDispatched() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c, false), 2);
        run(c);
        assertThat(requests(c, r, "requested") + requests(c, r, "dispatched")).isZero();
        assertThat(row(c, r)).containsEntry("status", "callback");
    }

    @Test
    void rc08_09_11_cancelReopensOnceAndOnlyTheLinkedRecallInThatClinic() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        run(c);
        UUID a = appt(c, p, c.doctor(), in(3), "scheduled");
        inTenantTx(c.t().id(), () -> bookings.appointmentBooked(c.t().id(), null, p, c.doctor(), a, in(3)));
        assertThat(row(c, r)).containsEntry("status", "booked");
        // another clinic cancelling the same id, and an unrelated id, leave it alone
        inTenantTx(other.t().id(), () -> bookings.appointmentCancelled(other.t().id(), null, a));
        inTenantTx(c.t().id(), () -> bookings.appointmentCancelled(c.t().id(), null, UUID.randomUUID()));
        assertThat(row(c, r)).containsEntry("status", "booked");
        inTenantTx(c.t().id(), () -> bookings.appointmentCancelled(c.t().id(), null, a));
        inTenantTx(c.t().id(), () -> bookings.appointmentCancelled(c.t().id(), null, a));
        assertThat(row(c, r)).containsEntry("status", "messaged").containsEntry("booked_appointment_id", null);
        assertThat(audits(c, r, "recall_order.reopened")).isEqualTo(1);
        run(c); // reopened inside the repeat gap: nothing new goes out the same day
        assertThat(requests(c, r, "requested")).as("the first reminder was voided by the booking and is not resurrected").isZero();
        assertThat(requests(c, r, "cancelled")).isEqualTo(1);
        assertThat(requests(c, r, "requested") + requests(c, r, "dispatched")).isZero();
    }

    @Test
    void rc10_reopenedPastItsWindowFallsToCallbackWithoutALateMessage() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID r = recall(c, p, -10);
        UUID a = appt(c, p, c.doctor(), in(-9), "scheduled");
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET status = 'booked', booked_appointment_id = ? WHERE id = ?", a, r));
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE appointments SET status = 'cancelled' WHERE id = ?", a));
        inTenantTx(c.t().id(), () -> bookings.appointmentCancelled(c.t().id(), null, a));
        run(c);
        assertThat(requests(c, r, "requested")).isZero();
        assertThat(row(c, r)).containsEntry("status", "callback");
    }

    @Test
    void rc12_farFutureAndClosedRecallsAreUntouched() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID far = recall(c, p, 20);
        UUID cancelled = recall(c, p, 1);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET status = 'cancelled' WHERE id = ?", cancelled));
        UUID done = recall(c, p, 1);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_orders SET status = 'done' WHERE id = ?", done));
        assertThat(run(c)).isZero();
        assertThat(row(c, far)).containsEntry("status", "pending");
        assertThat(row(c, cancelled)).containsEntry("status", "cancelled");
        assertThat(row(c, done)).containsEntry("status", "done");
    }

    @Test
    void rc13_requestIsBulkLaneAndTheEventCarriesIdsOnly() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID r = recall(c, p, 2);
        run(c);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT priority FROM notification_requests WHERE purpose = 'recall_due' AND subject_id = ?", String.class, r))).isEqualTo("BULK");
        String payloads = inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT string_agg(payload::text, ' ') FROM outbox_events WHERE tenant_id = ? AND event_type IN ('engagement.recall.due.v1', 'comms.notification.requested.v1')",
                String.class, c.t().id()));
        assertThat(payloads).doesNotContain("Qa Pat").doesNotContain("+9190").doesNotContain("1990");
    }
}
