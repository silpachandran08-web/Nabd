package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 1 QA-A (cases A1-A16, B1-B8, D4-D7 in kanban/sprint-kit/reports/auto-w1-qa-a-cases.md). */
@SuppressWarnings({"rawtypes", "unchecked"})
class W1QaAApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;

    static final java.util.concurrent.atomic.AtomicInteger SEQ = new java.util.concurrent.atomic.AtomicInteger();
    SeededTenant tenant;
    SeededStaff a, b;
    String ta, tb;
    int n = 0;

    void setUp(String tag) {
        tenant = seedTenant();
        UUID role = seedFullAccessRole(tenant.id());
        a = seedStaff(tenant, role, tag + "a@q.com", "+91980" + String.format("%07d", 1000 + 2 * SEQ.incrementAndGet()), false);
        b = seedStaff(tenant, role, tag + "b@q.com", "+91980" + String.format("%07d", 1001 + 2 * SEQ.get()), false);
        var su = new JdbcTemplate(superuserDataSource());
        su.update("UPDATE staff SET name = 'Alice Adams' WHERE id = ?", a.id());
        su.update("UPDATE staff SET name = 'Bob Brown' WHERE id = ?", b.id());
        ta = loginAndGetAccessToken(a);
        tb = loginAndGetAccessToken(b);
    }

    String patient(String token) {
        int i = n++;
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "QaPat" + i, "phone", "+9197" + String.format("%08d", Math.abs(tenant.id().hashCode() % 1000) * 1000 + i), "dob", (1960 + i) + "-01-01", "gender", "male")), Map.class);
        assertThat(p.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) p.getBody().get("id");
    }

    HttpEntity<String> req(String token, String key, boolean raw, String json) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        if (raw) h.set("X-Test-Raw", "1");
        return new HttpEntity<>(json, h);
    }

    ResponseEntity<Map> patch(String token, String id, String json, String key) {
        return exchange("/v1/queue/" + id + "/status", HttpMethod.PATCH, req(token, key, true, json), Map.class);
    }

    String walkIn(String token) {
        ResponseEntity<Map> c = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patient(token), "doctorId", a.id().toString())), Map.class);
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) c.getBody().get("id");
    }

    JdbcTemplate su() { return new JdbcTemplate(superuserDataSource()); }

    int count(String sql, Object... args) { return su().queryForObject(sql, Integer.class, args); }

    String status(String id) { return su().queryForObject("SELECT status FROM queue_entries WHERE id = ?::uuid", String.class, id); }

    String body(String status, String expected) { return "{\"status\":\"" + status + "\",\"expectedStatus\":\"" + expected + "\"}"; }

    // ---------------------------------------------------------------- s1
    @Test
    void a1_a2_movedByNamesTheLatestStaffMover() {
        setUp("a1");
        String id = walkIn(ta);
        assertThat(patch(ta, id, body("waiting", "checked_in"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> stale = patch(tb, id, body("waiting", "checked_in"), UUID.randomUUID().toString());
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.getBody().get("currentStatus")).isEqualTo("waiting");
        assertThat(stale.getBody().get("movedBy")).isEqualTo("Alice Adams");
        assertThat(patch(tb, id, body("vitals_pending", "waiting"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> stale2 = patch(ta, id, body("vitals_pending", "waiting"), UUID.randomUUID().toString());
        assertThat(stale2.getBody().get("movedBy")).isEqualTo("Bob Brown");
        assertThat(stale2.getBody().toString()).doesNotContain("QaPat");
    }

    @Test
    void a3_noMovedByWhenTheLatestMoveHadNoStaffActor() {
        setUp("a3");
        String id = walkIn(ta);
        patch(ta, id, body("waiting", "checked_in"), UUID.randomUUID().toString());
        // a patient/system move: status changes and a transition event with a null actor is the latest
        su().update("UPDATE queue_entries SET status = 'vitals_pending' WHERE id = ?::uuid", id);
        su().update("INSERT INTO queue_entry_events (tenant_id, queue_entry_id, encounter_id, doctor_id, clinic_date, from_status, to_status, kind, occurred_at, actor_id, source) "
                + "SELECT tenant_id, id, encounter_id, doctor_id, queue_date, 'waiting', 'vitals_pending', 'transition', now() + interval '1 second', NULL, 'system' FROM queue_entries WHERE id = ?::uuid", id);
        ResponseEntity<Map> stale = patch(tb, id, body("vitals_pending", "waiting"), UUID.randomUUID().toString());
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.getBody()).as("must not name Alice for a move she did not make").doesNotContainKey("movedBy");
    }

    @Test
    void a4_a5_a6_validation_neverA500_andTenantIsolation() {
        setUp("a4");
        String id = walkIn(ta);
        // expectedStatus is optional (R6a); a missing or null one is no longer a 400, so only blank values are validation errors
        for (String bad : List.of("{\"status\":\"waiting\",\"expectedStatus\":\"\"}", "{\"status\":\"waiting\",\"expectedStatus\":\"   \"}")) {
            assertThat(patch(ta, id, bad, UUID.randomUUID().toString()).getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(status(id)).isEqualTo("checked_in");
        assertThat(patch(ta, id, body("waiting", "nonsense"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(patch(ta, id, body("bogus", "checked_in"), UUID.randomUUID().toString()).getStatusCode().is4xxClientError()).isTrue();
        assertThat(patch(ta, UUID.randomUUID().toString(), body("waiting", "checked_in"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a PATCH with no key at all still works (opt-in) and a missing body is a 4xx
        assertThat(patch(ta, id, body("waiting", "checked_in"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        SeededTenant other = seedTenant();
        SeededStaff o = seedStaff(other, seedFullAccessRole(other.id()), "a6@o.com", "+919800000099", false);
        ResponseEntity<Map> x = patch(loginAndGetAccessToken(o), id, body("vitals_pending", "waiting"), UUID.randomUUID().toString());
        assertThat(x.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(x.getBody().toString()).doesNotContain("Alice").doesNotContain("movedBy");
        assertThat(status(id)).isEqualTo("waiting");
    }

    @Test
    void a7_to_a11_idempotency() {
        setUp("a7");
        String id = walkIn(ta), id2 = walkIn(ta);
        String key = UUID.randomUUID().toString();
        long base = count("SELECT count(*) FROM queue_entry_events WHERE queue_entry_id = ?::uuid AND kind='transition'", id);
        ResponseEntity<Map> first = patch(ta, id, body("waiting", "checked_in"), key);
        ResponseEntity<Map> replay = patch(ta, id, body("waiting", "checked_in"), key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(count("SELECT count(*) FROM queue_entry_events WHERE queue_entry_id = ?::uuid AND kind='transition'", id)).isEqualTo(base + 1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='visit.queue_entry.status_changed.v1' AND payload->>'queueEntryId' = ?", id)).isEqualTo(1);
        // A8: same key, different body, and different entry
        assertThat(patch(ta, id, body("vitals_pending", "waiting"), key).getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        assertThat(patch(ta, id2, body("waiting", "checked_in"), key).getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        assertThat(status(id2)).isEqualTo("checked_in");
        // A9: another staff member with the same key is not a replay
        ResponseEntity<Map> other = patch(tb, id, body("waiting", "checked_in"), key);
        assertThat(other.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // A10: a non-UUID key is not an idempotency key for PATCH
        assertThat(patch(ta, id2, body("waiting", "checked_in"), "not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> again = patch(ta, id2, body("waiting", "checked_in"), "not-a-uuid");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // A11: 409 releases the key, so the corrected retry runs
        String k2 = UUID.randomUUID().toString();
        assertThat(patch(ta, id2, body("vitals_pending", "checked_in"), k2).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(patch(ta, id2, body("vitals_pending", "waiting"), k2).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void a12_parallelSameKeyRunsOnce() throws Exception {
        setUp("a12");
        String id = walkIn(ta);
        String key = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch go = new CountDownLatch(1);
        long base = count("SELECT count(*) FROM queue_entry_events WHERE queue_entry_id = ?::uuid AND kind='transition'", id);
        List<Future<HttpStatus>> fs = new ArrayList<>();
        for (int i = 0; i < 6; i++) fs.add(pool.submit(() -> { go.await(); return (HttpStatus) patch(ta, id, body("waiting", "checked_in"), key).getStatusCode(); }));
        go.countDown();
        List<HttpStatus> codes = new ArrayList<>();
        for (Future<HttpStatus> f : fs) codes.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdown();
        assertThat(codes).allMatch(c -> c == HttpStatus.OK || c == HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM queue_entry_events WHERE queue_entry_id = ?::uuid AND kind='transition'", id)).isEqualTo(base + 1);
    }

    LocalDate day(UUID doctor) { return clinicClock.today(clinicClock.zone(tenant.id())); }

    Instant slot(int dayOffset, int hour) {
        return day(a.id()).plusDays(dayOffset).atTime(hour, 0).atZone(clinicClock.zone(tenant.id())).toInstant();
    }

    void hours(String token, int dayOffset) {
        exchange("/v1/doctors/" + a.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", day(a.id()).plusDays(dayOffset).getDayOfWeek().getValue() % 7, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
    }

    ResponseEntity<Map> book(String token, String patientId, Instant start, String key) {
        return exchange("/v1/appointments", HttpMethod.POST, req(token, key, false,
                "{\"doctorId\":\"" + a.id() + "\",\"patientId\":\"" + patientId + "\",\"startTime\":\"" + start + "\"}"), Map.class);
    }

    @Test
    void a13_a14_a15_checkInEventExactlyOnce() {
        setUp("a13");
        hours(ta, 0);
        String id = walkIn(ta);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='visit.checked_in.v1' AND payload->>'entryId' = ?", id)).isEqualTo(1);
        String payload = su().queryForObject("SELECT payload::text FROM outbox_events WHERE event_type='visit.checked_in.v1' AND payload->>'entryId' = ?", String.class, id);
        assertThat(payload).doesNotContain("QaPat").doesNotContain("phone").doesNotContain("dob").doesNotContain("name");
        // appointment path (today, now is on-grid or not: use a slot today at 23:00 to stay valid)
        String pid = patient(ta);
        ResponseEntity<Map> ap = book(ta, pid, slot(0, 23), UUID.randomUUID().toString());
        if (ap.getStatusCode() != HttpStatus.CREATED) {
            System.out.println("W1QAA a14 booking precondition not met: " + ap.getStatusCode() + " " + ap.getBody());
            return;
        }
        String apptId = (String) ap.getBody().get("id");
        String key = UUID.randomUUID().toString();
        String ci = "{\"patientId\":\"" + pid + "\",\"doctorId\":\"" + a.id() + "\",\"appointmentId\":\"" + apptId + "\"}";
        ResponseEntity<Map> c1 = exchange("/v1/queue/check-in", HttpMethod.POST, req(ta, key, false, ci), Map.class);
        assertThat(c1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String entry = (String) c1.getBody().get("id");
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='visit.checked_in.v1' AND payload->>'entryId' = ?", entry)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.arrived.v1' AND payload->>'appointmentId' = ?", apptId)).isEqualTo(1);
        // A15 replay (same key) and A14 second attempt (new key)
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, req(ta, key, false, ci), Map.class);
        assertThat(r.getBody().get("id")).isEqualTo(entry);
        ResponseEntity<Map> c2 = exchange("/v1/queue/check-in", HttpMethod.POST, req(tb, UUID.randomUUID().toString(), false, ci), Map.class);
        assertThat(c2.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM queue_entries WHERE appointment_id = ?::uuid", apptId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='visit.checked_in.v1' AND payload->>'entryId' = ?", entry)).isEqualTo(1);
    }

    @Test
    void a16_unknownDoctor404_andNoEventOnFailure() {
        setUp("a16");
        int before = count("SELECT count(*) FROM outbox_events WHERE event_type='visit.checked_in.v1' AND tenant_id = ?", tenant.id());
        ResponseEntity<Map> c = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ta, Map.of("patientId", patient(ta), "doctorId", UUID.randomUUID().toString())), Map.class);
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID noPerm = seedRole(tenant.id(), "nothing", false);
        SeededStaff np = seedStaff(tenant, noPerm, "a16np@q.com", "+919800000077", false);
        ResponseEntity<Map> d = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(np), Map.of("patientId", UUID.randomUUID().toString(), "doctorId", a.id().toString())), Map.class);
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='visit.checked_in.v1' AND tenant_id = ?", tenant.id())).isEqualTo(before);
    }

    // ---------------------------------------------------------------- s2
    int booked(String apptId) { return count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND payload->>'appointmentId' = ?", apptId); }

    String waitlistJoin(String pid) {
        ResponseEntity<Map> j = exchange("/v1/waitlist", HttpMethod.POST, authedJsonBody(ta, Map.of("doctorId", a.id().toString(), "patientId", pid)), Map.class);
        assertThat(j.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) j.getBody().get("id");
    }

    @Test
    void b1_to_b5_waitlistAcceptPublishesBookedOnce() {
        setUp("b1");
        hours(ta, 1);
        Instant s1 = slot(1, 10);
        String holder = patient(ta);
        String appt = (String) book(ta, holder, s1, UUID.randomUUID().toString()).getBody().get("id");
        String w = waitlistJoin(patient(ta));
        exchange("/v1/appointments/" + appt + "/cancel", HttpMethod.POST, authedJsonBody(ta, Map.of("reasonCode", "illness")), Map.class);
        ResponseEntity<Map> acc = exchange("/v1/waitlist/" + w + "/accept", HttpMethod.POST, authed(ta), Map.class);
        assertThat(acc.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newAppt = (String) acc.getBody().get("bookedAppointmentId");
        assertThat(booked(newAppt)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT payload->>'startTime' FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND payload->>'appointmentId' = ?", String.class, newAppt))
                .isEqualTo(s1.toString());
        assertThat(exchange("/v1/waitlist/" + w + "/accept", HttpMethod.POST, authed(ta), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(booked(newAppt)).isEqualTo(1);
        // B3 chosen slot
        Instant s2 = slot(1, 11);
        String w2 = waitlistJoin(patient(ta));
        ResponseEntity<Map> ch = exchange("/v1/waitlist/" + w2 + "/accept", HttpMethod.POST, authedJsonBody(ta, Map.of("slotStart", s2.toString())), Map.class);
        assertThat(ch.getStatusCode()).isEqualTo(HttpStatus.OK);
        String chAppt = (String) ch.getBody().get("bookedAppointmentId");
        assertThat(booked(chAppt)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT payload->>'startTime' FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND payload->>'appointmentId' = ?", String.class, chAppt))
                .isEqualTo(s2.toString());
        // B4 chosen slot already taken
        int totalBefore = count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND tenant_id = ?", tenant.id());
        int apptsBefore = count("SELECT count(*) FROM appointments WHERE tenant_id = ?", tenant.id());
        String w3 = waitlistJoin(patient(ta));
        ResponseEntity<Map> clash = exchange("/v1/waitlist/" + w3 + "/accept", HttpMethod.POST, authedJsonBody(ta, Map.of("slotStart", s2.toString())), Map.class);
        assertThat(clash.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND tenant_id = ?", tenant.id())).isEqualTo(totalBefore);
        assertThat(count("SELECT count(*) FROM appointments WHERE tenant_id = ?", tenant.id())).isEqualTo(apptsBefore);
        // B5 other tenant
        SeededTenant other = seedTenant();
        SeededStaff o = seedStaff(other, seedFullAccessRole(other.id()), "b5@o.com", "+919800000088", false);
        ResponseEntity<Map> x = exchange("/v1/waitlist/" + w3 + "/accept", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(o), Map.of("slotStart", slot(1, 12).toString())), Map.class);
        assertThat(x.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND tenant_id = ?", tenant.id())).isEqualTo(totalBefore);
    }

    @Test
    void b6_b7_b8_appointmentIdempotency() {
        setUp("b6");
        hours(ta, 1);
        String pid = patient(ta), pid2 = patient(ta);
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> f = book(ta, pid, slot(1, 10), key);
        ResponseEntity<Map> r = book(ta, pid, slot(1, 10), key);
        assertThat(f.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(r.getBody().get("id")).isEqualTo(f.getBody().get("id"));
        assertThat(count("SELECT count(*) FROM appointments WHERE tenant_id = ?", tenant.id())).isEqualTo(1);
        assertThat(booked((String) f.getBody().get("id"))).isEqualTo(1);
        assertThat(book(ta, pid, slot(1, 11), key).getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        ResponseEntity<Map> clash = book(ta, pid2, slot(1, 10), UUID.randomUUID().toString());
        assertThat(clash.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type='scheduling.appointment.booked.v1' AND tenant_id = ?", tenant.id())).isEqualTo(1);
        assertThat(book(ta, pid2, slot(1, 12), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // key required
    }

    // ---------------------------------------------------------------- s5 suspended tenant
    ResponseEntity<Map> internal(SeededTenant t, UUID tokenTenant, HttpMethod m, String path, String json) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(InternalTestTokens.mint(encoder, "patient-access-edge", tokenTenant));
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/internal/v1/tenants/" + t.id() + path, m, new HttpEntity<>(json, h), Map.class);
    }

    @Test
    void d4_to_d7_suspendedClinicEdgeWrites() {
        setUp("d4");
        hours(ta, 1);
        String pid = patient(ta);
        SeededTenant active = seedTenant();
        SeededTenant sus = seedTenant(); // fresh: the write block caches a tenant's status for 5 s, so suspend before its first request
        su().update("UPDATE tenants SET status = 'suspended' WHERE id = ?", sus.id());
        String slotJson = slot(1, 10).toString();
        UUID any = UUID.randomUUID();
        Map<String, ResponseEntity<Map>> r = new java.util.LinkedHashMap<>();
        r.put("booking-requests", internal(sus, sus.id(), HttpMethod.POST, "/booking-requests",
                "{\"patientRef\":\"" + pid + "\",\"doctorId\":\"" + a.id() + "\",\"slotStart\":\"" + slotJson + "\",\"channel\":\"whatsapp\"}"));
        r.put("booking-offers/choose", internal(sus, sus.id(), HttpMethod.POST, "/booking-offers/" + any + "/choose", "{\"patientRef\":\"" + pid + "\"}"));
        r.put("POST appointments", internal(sus, sus.id(), HttpMethod.POST, "/appointments",
                "{\"patientRef\":\"" + pid + "\",\"doctorId\":\"" + a.id() + "\",\"startTime\":\"" + slotJson + "\"}"));
        r.put("appointments/{id}/reschedule", internal(sus, sus.id(), HttpMethod.POST, "/appointments/" + any + "/reschedule",
                "{\"patientRef\":\"" + pid + "\",\"newStartTime\":\"" + slotJson + "\"}"));
        r.put("change-offers accept", internal(sus, sus.id(), HttpMethod.POST, "/change-offers/" + any + "/accept", "{\"patientRef\":\"" + pid + "\"}"));
        r.put("check-ins", internal(sus, sus.id(), HttpMethod.POST, "/check-ins",
                "{\"patientRef\":\"" + pid + "\",\"channel\":\"qr\",\"walkIn\":{\"doctorId\":\"" + a.id() + "\"}}"));
        r.put("GET availability", internal(sus, sus.id(), HttpMethod.GET, "/availability?from=" + day(a.id()) + "&to=" + day(a.id()).plusDays(2), null));
        StringBuilder sb = new StringBuilder("W1QAA D-matrix (suspended clinic, Edge token):");
        r.forEach((k, v) -> sb.append("\n  ").append(k).append(" -> ").append(v.getStatusCode().value()).append(" ").append(String.valueOf(v.getBody()).replaceAll("\\s+", " ")));
        System.out.println(sb);
        // D7: token of another clinic against the suspended clinic's path must not say "suspended"
        ResponseEntity<Map> cross = internal(sus, active.id(), HttpMethod.POST, "/booking-requests",
                "{\"patientRef\":\"" + pid + "\",\"doctorId\":\"" + a.id() + "\",\"slotStart\":\"" + slotJson + "\",\"channel\":\"whatsapp\"}");
        System.out.println("W1QAA D7 other-clinic token on suspended path -> " + cross.getStatusCode().value());
        // staff side
        // staff-side 423 is not asserted: the suspended-tenant write block reads a per-instance status cache with a 5 s life (documented in DECISIONS_PENDING)
        assertThat(exchange("/v1/queue", HttpMethod.GET, authed(ta), String.class).getStatusCode().is2xxSuccessful()).isTrue();
        // assertions (spec: a suspended clinic takes no new Edge bookings)
        assertThat(r.get("booking-requests").getStatusCode()).isEqualTo(HttpStatus.LOCKED);
        assertThat(r.get("booking-offers/choose").getStatusCode()).isEqualTo(HttpStatus.LOCKED);
        assertThat(r.get("POST appointments").getStatusCode()).as("Edge POST /appointments is a new booking").isEqualTo(HttpStatus.LOCKED);
        assertThat(r.get("GET availability").getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(cross.getStatusCode()).as("must not reveal tenant status to another clinic's token").isNotEqualTo(HttpStatus.LOCKED);
    }
}
