package com.nabd.hms.engagement;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-055: the callback list unions recalls in 'callback' with missed follow-ups; call outcomes; the owner report reconciles with the orders. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com055CallbackListApiTest extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private record Clinic(SeededTenant t, UUID doctor, String token) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "cb" + System.nanoTime() + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        return new Clinic(t, doctor.id(), loginAndGetAccessToken(doctor));
    }

    private UUID patient(Clinic c) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Cb Patient " + System.nanoTime(), "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
    }

    private UUID recall(Clinic c, UUID patient, String status, int dueDaysAgo, UUID rule) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO recall_orders (tenant_id, patient_id, doctor_id, rule_id, source, due_date, status) VALUES (?,?,?,?,'consult',?,?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), rule, LocalDate.now(IST).minusDays(dueDaysAgo), status));
    }

    private UUID appointment(Clinic c, UUID patient, Instant start, String status, boolean followUp) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status, is_follow_up) VALUES (?,?,?,?,?,?,?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)), status, followUp));
    }

    private List<Map> list(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/recalls/callbacks", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map>) r.getBody().get("items");
    }

    private ResponseEntity<Map> log(Clinic c, UUID recall, Map<String, ?> body) {
        return exchange("/v1/recalls/" + recall + "/call-outcomes", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    @Test
    void callbackListUnionsRecallsAndMissedFollowUpsMostOverdueFirst() {
        Clinic c = clinic();
        UUID a = recall(c, patient(c), "callback", 20, null);
        UUID b = recall(c, patient(c), "callback", 5, null);
        recall(c, patient(c), "pending", 30, null);
        UUID missed = appointment(c, patient(c), Instant.now().minus(12, ChronoUnit.DAYS), "no_show", true);
        list(c); // warm the pool and the plan; the AC's 300 ms is a warm read
        long t0 = System.nanoTime();
        List<Map> items = list(c);
        assertThat(items).extracting(m -> m.get("kind")).containsExactly("recall", "missed_follow_up", "recall");
        assertThat(items.get(0)).containsEntry("recallId", a.toString()).containsEntry("daysOverdue", 20);
        assertThat(items.get(1)).containsEntry("appointmentId", missed.toString());
        assertThat(items.get(2)).containsEntry("recallId", b.toString());
        assertThat((Map) items.get(0).get("patient")).containsKeys("id", "name", "phone");
        assertThat((System.nanoTime() - t0) / 1_000_000).as("ms (warm, AC < 300)").isLessThan(300);
    }

    @Test
    void bookedOutcomeBooksTheRecallAndItLeavesTheList() {
        Clinic c = clinic();
        UUID p = patient(c);
        UUID r = recall(c, p, "callback", 3, null);
        assertThat(log(c, r, Map.of("outcome", "booked")).getStatusCode().value()).as("no appointment yet").isEqualTo(422);
        UUID appt = appointment(c, p, Instant.now().plus(3, ChronoUnit.DAYS), "scheduled", false);
        ResponseEntity<Map> ok = log(c, r, Map.of("outcome", "booked"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(ok.getBody()).containsEntry("status", "booked");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT status, booked_appointment_id FROM recall_orders WHERE id = ?", r)))
                .containsEntry("status", "booked").containsEntry("booked_appointment_id", appt);
        assertThat(list(c)).isEmpty();
        assertThat(log(c, r, Map.of("outcome", "no_answer")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void bookedOutcomeRefusesAnotherPatientsAppointment() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c), "callback", 3, null);
        UUID other = appointment(c, patient(c), Instant.now().plus(3, ChronoUnit.DAYS), "scheduled", false);
        assertThat(log(c, r, Map.of("outcome", "booked", "appointmentId", other.toString())).getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void noAnswerTwiceKeepsTheRowWithAttemptsAndTryAgainDate() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c), "callback", 3, null);
        assertThat(log(c, r, Map.of("outcome", "no_answer")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> second = log(c, r, Map.of("outcome", "no_answer", "snoozeDays", 2));
        assertThat(second.getBody()).containsEntry("attempts", 2).containsEntry("status", "callback");
        List<Map> items = list(c);
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("attempts", 2).containsEntry("lastOutcome", "no_answer")
                .containsEntry("tryAgainDate", LocalDate.now(IST).plusDays(2).toString());
    }

    @Test
    void snoozeHidesUntilTheDateAndDeclinedClosesTheRecall() {
        Clinic c = clinic();
        UUID s = recall(c, patient(c), "callback", 3, null);
        UUID d = recall(c, patient(c), "callback", 4, null);
        assertThat(log(c, s, Map.of("outcome", "snoozed")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(log(c, d, Map.of("outcome", "declined")).getBody()).containsEntry("status", "cancelled");
        assertThat(list(c)).isEmpty();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE recall_call_outcomes SET snooze_until = current_date - 1 WHERE recall_id = ?", s));
        assertThat(list(c)).hasSize(1);
    }

    @Test
    void anotherTenantsRecallIsNotFoundAndNotListed() {
        Clinic mine = clinic();
        Clinic theirs = clinic();
        UUID r = recall(theirs, patient(theirs), "callback", 3, null);
        assertThat(log(mine, r, Map.of("outcome", "declined")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(list(mine)).isEmpty();
    }

    @Test
    void ownerReportReconcilesWithTheOrders() {
        Clinic c = clinic();
        UUID tid = c.t().id();
        UUID rule = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO recall_rules (tenant_id, name, trigger_type, trigger_ref, interval_days) VALUES (?, 'Scaling', 'charge', 'Scaling', 183) RETURNING id", UUID.class, tid));
        UUID p1 = patient(c);
        UUID r1 = recall(c, p1, "messaged", 0, rule);
        recall(c, patient(c), "pending", 0, rule);
        recall(c, patient(c), "callback", 0, null);
        inTenantTx(tid, () -> jdbc.update("UPDATE recall_orders SET messages_sent = 1 WHERE id = ?", r1));
        UUID appt = appointment(c, p1, Instant.now().plus(1, ChronoUnit.DAYS), "completed", false);
        inTenantTx(tid, () -> {
            UUID q = jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, appointment_id, status) "
                    + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,?,'completed') RETURNING id", UUID.class,
                    tid, p1, c.doctor(), tid, 1 + (int) (Math.random() * 1_000_000), appt);
            jdbc.update("INSERT INTO invoices (tenant_id, queue_entry_id, patient_id, doctor_id, subtotal, tax, total, created_by) VALUES (?,?,?,?,250,0,250,?)",
                    tid, q, p1, c.doctor(), c.doctor());
            jdbc.update("UPDATE recall_orders SET status = 'booked', booked_appointment_id = ? WHERE id = ?", appt, r1);
        });
        String month = LocalDate.now(IST).toString().substring(0, 7);
        Map byRule = exchange("/v1/owner/reports/recalls?month=" + month + "&groupBy=rule", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        List<Map> rows = (List<Map>) byRule.get("rows");
        Map scaling = rows.stream().filter(m -> "Scaling".equals(m.get("label"))).findFirst().orElseThrow();
        assertThat(scaling).containsEntry("due", 2).containsEntry("messaged", 1).containsEntry("booked", 1).containsEntry("revenueMinor", 25000);
        assertThat(((Number) scaling.get("conversionPct")).doubleValue()).isEqualTo(50.0);
        assertThat(rows.stream().mapToInt(m -> (int) m.get("due")).sum()).isEqualTo(3);
        List<Map> byDoctor = (List<Map>) exchange("/v1/owner/reports/recalls?month=" + month + "&groupBy=doctor", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("rows");
        assertThat(byDoctor).hasSize(1);
        assertThat(byDoctor.get(0)).containsEntry("due", 3).containsEntry("booked", 1);
        assertThat(exchange("/v1/owner/reports/recalls?month=nope", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
