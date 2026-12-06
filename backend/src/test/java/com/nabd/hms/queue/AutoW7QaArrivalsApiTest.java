package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** W7 QA-A: R-ARRIVALS-UI backend surface (ACC-001 delay/check-in, ACC-011 token on board, COM-006 reminder status). Cases AR-01..AR-12. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW7QaArrivalsApiTest extends ApiTestBase {

    private static final ZoneId Z = ZoneId.of("Asia/Kolkata");

    private record Ctx(SeededTenant tenant, SeededStaff doctor, String token, LocalDate day) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Ctx ctx() {
        SeededTenant t = seedTenant();
        su().update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff d = seedStaff(t, seedFullAccessRole(t.id()), "w7ar-" + UUID.randomUUID() + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 89999999)), false);
        return new Ctx(t, d, loginAndGetAccessToken(d), LocalDate.now(Z).plusDays(1));
    }

    private String patient(Ctx c) {
        int n = (int) (Math.random() * 8999999) + 1000000;
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token, Map.of("name", "Q" + UUID.randomUUID().toString().substring(0, 8) + " Zq",
                "phone", "+9197" + n + "0", "dob", "1985-05-05", "gender", "female", "confirmedNotDuplicate", true)), Map.class).getBody().get("id");
    }

    private void hours(Ctx c, LocalDate d, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("dayOfWeek", d.getDayOfWeek().getValue() % 7, "startTime", "08:00:00", "endTime", "18:00:00", "slotMinutes", 15));
        body.putAll(extra);
        assertThat(exchange("/v1/doctors/" + c.doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(c.token, body), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private Map<String, Object> book(Ctx c, String patient, LocalDate d, int hour) {
        ResponseEntity<Map> r = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.token, Map.of("doctorId", c.doctor.id().toString(),
                "patientId", patient, "startTime", d.atTime(hour, 0).atZone(Z).toInstant().toString())), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private ResponseEntity<Map> announce(Ctx c, Map<String, Object> body) {
        return exchange("/v1/doctors/" + c.doctor.id() + "/delay", HttpMethod.POST, authedJsonBody(c.token, body), Map.class);
    }

    private ResponseEntity<Map> announceMin(Ctx c, Object m) {
        return announce(c, Map.of("delayMinutes", m, "reason", "traffic"));
    }

    private void clear(Ctx c) {
        exchange("/v1/doctors/" + c.doctor.id() + "/delay/clear", HttpMethod.POST, authed(c.token), Void.class);
    }

    private static Map<String, Object> bookingOf(Map<String, Object> day, String apptId) {
        for (Map<String, Object> s : (List<Map<String, Object>>) day.get("sessions"))
            for (Map<String, Object> r : (List<Map<String, Object>>) s.get("rows"))
                for (Map<String, Object> c : (List<Map<String, Object>>) r.get("cells"))
                    for (Map<String, Object> b : (List<Map<String, Object>>) c.get("bookings"))
                        if (apptId.equals(b.get("appointmentId"))) return b;
        return null;
    }

    private Map<String, Object> board(Ctx c, LocalDate d) {
        return exchange("/v1/schedule/day?date=" + d, HttpMethod.GET, authed(c.token), Map.class).getBody();
    }

    // AR-01: delay boundary values 1 and 240 accepted, 0/-1/241/non-numeric/missing are 400 (never 500)
    @Test
    void delayBoundaries() {
        Ctx c = ctx();
        for (Object bad : List.of(0, -1, 241, 100000, 2147483648L)) {
            ResponseEntity<Map> r = announceMin(c, bad);
            assertThat(r.getStatusCode()).as("delay " + bad + " " + r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        ResponseEntity<Map> str = announceMin(c, "abc");
        assertThat(str.getStatusCode()).as("string " + str.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> dec = announceMin(c, 30.5);
        assertThat(dec.getStatusCode().is5xxServerError()).as("decimal " + dec.getBody()).isFalse();
        clear(c);
        ResponseEntity<Map> missing = announce(c, Map.of("reason", "x"));
        assertThat(missing.getStatusCode()).as("missing " + missing.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(announceMin(c, 1).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        clear(c);
        assertThat(announceMin(c, 240).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Integer rows = su().queryForObject("SELECT count(*) FROM doctor_delays WHERE tenant_id = ?", Integer.class, c.tenant.id());
        assertThat(rows).isEqualTo(3); // 30.5 is truncated to 30 and accepted (Jackson coercion), plus 1 and 240
    }

    // AR-02: a second announcement while one is active is a 409, and clear then re-announce works
    @Test
    void secondActiveDelayIs409ThenClearAllowsNew() {
        Ctx c = ctx();
        assertThat(announceMin(c, 20).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> r = announceMin(c, 30);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("type")).asString().contains("delay-already-active");
        clear(c);
        assertThat(announceMin(c, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // AR-03: 6 simultaneous announcements -> exactly one 201, rest 409, one active row, never 5xx
    @Test
    void sixConcurrentAnnouncesExactlyOneWins() throws Exception {
        Ctx c = ctx();
        List<CompletableFuture<Integer>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) { final int m = 10 + i; fs.add(CompletableFuture.supplyAsync(() -> announceMin(c, m).getStatusCode().value())); }
        List<Integer> codes = new java.util.ArrayList<>();
        for (var f : fs) codes.add(f.get());
        assertThat(codes.stream().filter(x -> x == 201).count()).as(codes.toString()).isEqualTo(1L);
        assertThat(new HashSet<>(codes)).isSubsetOf(201, 409);
        assertThat(su().queryForObject("SELECT count(*) FROM doctor_delays WHERE tenant_id = ? AND cleared_at IS NULL", Integer.class, c.tenant.id())).isEqualTo(1);
    }

    // AR-04: delay is permission-gated (queue:write) and tenant scoped
    @Test
    void delayRequiresPermissionAndIsTenantScoped() {
        Ctx c = ctx();
        UUID ro = seedRole(c.tenant.id(), "Viewer", false, new ModuleGrant("queue", true, false, false, false, false, false, false));
        SeededStaff v = seedStaff(c.tenant, ro, "w7v-" + UUID.randomUUID() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        String vt = loginAndGetAccessToken(v);
        ResponseEntity<Map> denied = exchange("/v1/doctors/" + c.doctor.id() + "/delay", HttpMethod.POST, authedJsonBody(vt, Map.of("delayMinutes", 10, "reason", "x")), Map.class);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Ctx other = ctx();
        ResponseEntity<Map> cross = exchange("/v1/doctors/" + c.doctor.id() + "/delay", HttpMethod.POST, authedJsonBody(other.token, Map.of("delayMinutes", 10, "reason", "x")), Map.class);
        assertThat(cross.getStatusCode().is4xxClientError()).as(String.valueOf(cross.getBody())).isTrue();
        assertThat(cross.getStatusCode()).isNotEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT count(*) FROM doctor_delays WHERE doctor_id = ?", Integer.class, c.doctor.id())).isZero();
    }

    // AR-05: check-in of tomorrow's and yesterday's appointment is 409 appointment-not-today, no queue row
    @Test
    void checkInOnlyOnTheAppointmentDay() {
        Ctx c = ctx();
        for (int d = 0; d < 7; d++) hours(c, LocalDate.now(Z).plusDays(d), Map.of());
        String p = patient(c);
        Map<String, Object> appt = book(c, p, c.day, 11);
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token, Map.of("patientId", p, "doctorId", c.doctor.id().toString(), "appointmentId", appt.get("id"))), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("type")).asString().contains("appointment-not-today");
        // yesterday: force the stored time back a day
        su().update("UPDATE appointments SET start_time = start_time - interval '2 days', end_time = end_time - interval '2 days' WHERE id = ?::uuid", appt.get("id"));
        ResponseEntity<Map> y = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token, Map.of("patientId", p, "doctorId", c.doctor.id().toString(), "appointmentId", appt.get("id"))), Map.class);
        assertThat(y.getStatusCode()).as(String.valueOf(y.getBody())).isEqualTo(HttpStatus.CONFLICT);
        assertThat(su().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant.id())).isZero();
        // unknown appointment id and another tenant's appointment: 404, not 500
        ResponseEntity<Map> unk = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token, Map.of("patientId", p, "doctorId", c.doctor.id().toString(), "appointmentId", UUID.randomUUID().toString())), Map.class);
        assertThat(unk.getStatusCode().is4xxClientError()).as(String.valueOf(unk.getBody())).isTrue();
        Ctx o = ctx();
        ResponseEntity<Map> x = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(o.token, Map.of("patientId", patient(o), "doctorId", o.doctor.id().toString(), "appointmentId", appt.get("id"))), Map.class);
        assertThat(x.getStatusCode().is4xxClientError()).as(String.valueOf(x.getBody())).isTrue();
    }

    // AR-06: slot booking on the board has bookingKind slot/null and no sessionToken; token booking has Token N
    @Test
    void boardCarriesTokenForTokenSessionsOnly() {
        Ctx c = ctx();
        hours(c, c.day, Map.of("sessionMode", "token", "maxPatients", 5, "onlineCap", 5, "label", "Evening OPD"));
        String p1 = patient(c), p2 = patient(c);
        Map<String, Object> a1 = book(c, p1, c.day, 10), a2 = book(c, p2, c.day, 10);
        Map<String, Object> day = board(c, c.day);
        Map<String, Object> b1 = bookingOf(day, (String) a1.get("id")), b2 = bookingOf(day, (String) a2.get("id"));
        assertThat(b1).as("token booking on board").isNotNull();
        assertThat(b1.get("bookingKind")).isEqualTo("token");
        assertThat(b1.get("sessionToken")).isEqualTo(1);
        assertThat(b2.get("sessionToken")).isEqualTo(2);
    }

    @Test
    void boardSlotBookingHasNoToken() {
        Ctx c = ctx();
        hours(c, c.day, Map.of());
        Map<String, Object> a = book(c, patient(c), c.day, 9);
        Map<String, Object> b = bookingOf(board(c, c.day), (String) a.get("id"));
        assertThat(b).isNotNull();
        assertThat(b.get("bookingKind")).isIn("slot", null);
        assertThat(b.get("sessionToken")).isNull();
    }

    // AR-07: reminder status = latest request by created_at; blocked/cancelled -> failed; no message yet -> queued; other tenant sees none
    @Test
    void reminderStatusIsLatestAndMapsBlockedAndQueued() {
        Ctx c = ctx();
        hours(c, c.day, Map.of());
        String p = patient(c);
        String a1 = (String) book(c, p, c.day, 9).get("id"), a2 = (String) book(c, p, c.day, 10).get("id"), a3 = (String) book(c, p, c.day, 11).get("id"), a4 = (String) book(c, p, c.day, 12).get("id");
        UUID m1 = UUID.randomUUID();
        su().update("INSERT INTO whatsapp_messages (id, tenant_id, patient_id, to_phone, template_name, language, status) VALUES (?,?,?::uuid,'x','appt_reminder_24h','en','delivered')", m1, c.tenant.id(), p);
        req(c, a1, "appt_reminder_24h", "dispatched", m1, "2025-01-01T00:00:00Z");
        UUID m1b = UUID.randomUUID();
        su().update("INSERT INTO whatsapp_messages (id, tenant_id, patient_id, to_phone, template_name, language, status) VALUES (?,?,?::uuid,'x','appt_nudge','en','failed')", m1b, c.tenant.id(), p);
        req(c, a1, "appt_nudge", "dispatched", m1b, "2025-01-02T00:00:00Z"); // latest -> failed
        req(c, a2, "appt_reminder_2h", "blocked", null, "2025-01-01T00:00:00Z"); // -> failed
        req(c, a3, "appt_reminder_24h", "requested", null, "2025-01-01T00:00:00Z"); // -> queued
        // a4: a non-reminder purpose must not show
        req(c, a4, "appt_confirmation", "dispatched", null, "2025-01-01T00:00:00Z");
        Map<String, Object> day = board(c, c.day);
        assertThat(bookingOf(day, a1).get("reminderStatus")).isEqualTo("failed");
        assertThat(bookingOf(day, a2).get("reminderStatus")).isEqualTo("failed");
        assertThat(bookingOf(day, a3).get("reminderStatus")).isEqualTo("queued");
        assertThat(bookingOf(day, a4).get("reminderStatus")).isNull();
        // another tenant's board never includes this tenant's bookings
        Ctx o = ctx();
        hours(o, o.day, Map.of());
        assertThat(bookingOf(board(o, o.day), a1)).isNull();
    }

    private void req(Ctx c, String appt, String purpose, String status, UUID msg, String at) {
        su().update("INSERT INTO notification_requests (id, tenant_id, purpose, subject_type, subject_id, recipient_patient_id, priority, channel_policy, dedupe_key, status, message_id, created_at) "
                        + "VALUES (?,?,?,'appointment',?::uuid,(SELECT patient_id FROM appointments WHERE id = ?::uuid),'REMINDER','WHATSAPP_THEN_SMS',?,?,?, ?)",
                UUID.randomUUID(), c.tenant.id(), purpose, appt, appt, purpose + ":" + appt, status, msg, java.sql.Timestamp.from(Instant.parse(at)));
    }

    // AR-08: schedule board needs queue/schedule read permission
    @Test
    void boardWithoutAnyGrantIs403() {
        Ctx c = ctx();
        UUID none = seedRole(c.tenant.id(), "Nobody", false, new ModuleGrant("reports", true, false, false, false, false, false, false));
        SeededStaff s = seedStaff(c.tenant, none, "w7n-" + UUID.randomUUID() + "@a.com", "+9194" + (10000000 + (int) (Math.random() * 89999999)), false);
        ResponseEntity<Map> r = exchange("/v1/schedule/day?date=" + c.day, HttpMethod.GET, authed(loginAndGetAccessToken(s)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
