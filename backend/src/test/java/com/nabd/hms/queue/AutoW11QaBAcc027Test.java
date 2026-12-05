package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 11 QA-B: independent ACC-027 probes (see auto-w11-qa-b-testcases.md A1-A16). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaBAcc027Test extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 200_000) + 300_000);

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.ClinicClock clock;

    private record Clinic(SeededTenant tenant, SeededStaff doctor, String staffToken, String edgeToken) {
        String base() {
            return "/internal/v1/tenants/" + tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "qb" + SEQ.incrementAndGet() + "@a.com", "+9197" + (10000000 + SEQ.incrementAndGet()), false);
        String token = loginAndGetAccessToken(doctor);
        LocalDate day = clock.today(t.id()).plusDays(1);
        exchange("/v1/doctors/" + doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", day.getDayOfWeek().getValue() % 7, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        return new Clinic(t, doctor, token, InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private LocalDate tomorrow(Clinic c) {
        return clock.today(c.tenant().id()).plusDays(1);
    }

    private Instant slot(Clinic c, int hour) {
        return tomorrow(c).atTime(hour, 0).atZone(clock.zone(c.tenant().id())).toInstant();
    }

    /** {patientId, patientRef, phone} */
    private String[] patient(Clinic c) throws Exception {
        int n = SEQ.incrementAndGet();
        String phone = "+9198" + String.format("%08d", n);
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("name", "QaB Waiter" + n, "phone", phone,
                "dob", LocalDate.of(1950, 1, 1).plusDays(n % 9000).toString(), "gender", "male")), Map.class);
        assertThat(r.getStatusCode()).as("register %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.replaceAll("\\D", "").getBytes(StandardCharsets.UTF_8)));
        List<Map<String, Object>> members = (List<Map<String, Object>>) exchange(c.base() + "/households/" + hash, HttpMethod.GET, authed(c.edgeToken()), Map.class).getBody().get("members");
        return new String[]{(String) r.getBody().get("id"), (String) members.get(0).get("patientRef"), phone};
    }

    private ResponseEntity<Map> join(Clinic c, String token, String ref, Map<String, Object> scope, Object date) {
        Map<String, Object> body = new LinkedHashMap<>(scope);
        if (ref != null) body.put("patientRef", ref);
        if (date != null) body.put("date", date.toString());
        return exchange(c.base() + "/waitlist", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> join(Clinic c, String ref, Map<String, Object> scope, Object date) {
        return join(c, c.edgeToken(), ref, scope, date);
    }

    private ResponseEntity<Map> offerCall(Clinic c, String token, String entryId, String verb, String ref, Object slot) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (slot != null) body.put("slotStart", slot.toString());
        if (ref != null) body.put("patientRef", ref);
        return exchange(c.base() + "/waitlist/offers/" + entryId + "/" + verb, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> offerCall(Clinic c, String entryId, String verb, String ref, Object slot) {
        return offerCall(c, c.edgeToken(), entryId, verb, ref, slot);
    }

    private String book(Clinic c, String patientId, Instant start) {
        ResponseEntity<Map> r = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of(
                "doctorId", c.doctor().id().toString(), "patientId", patientId, "startTime", start.toString())), Map.class);
        assertThat(r.getStatusCode()).as("book %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private void cancel(Clinic c, String appt) {
        assertThat(exchange("/v1/appointments/" + appt + "/cancel", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("reasonCode", "illness")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private String status(String entryId) {
        return su().queryForObject("SELECT status FROM waitlist_entries WHERE id = ?::uuid", String.class, entryId);
    }

    private int scheduledAt(Clinic c, Instant slot) {
        return su().queryForObject("SELECT count(*) FROM appointments WHERE doctor_id = ? AND start_time = ? AND status = 'scheduled'", Integer.class,
                c.doctor().id(), java.sql.Timestamp.from(slot));
    }

    /** join + free the slot; returns {entryId, patientRef, patientId} with an open offer for `slot`. */
    private String[] offered(Clinic c, int hour) throws Exception {
        String[] w = patient(c), booker = patient(c);
        String entry = (String) join(c, w[1], Map.of("doctorId", c.doctor().id().toString()), tomorrow(c)).getBody().get("waitlistEntryId");
        cancel(c, book(c, booker[0], slot(c, hour)));
        assertThat(status(entry)).isEqualTo("offered");
        return new String[]{entry, w[1], w[0], booker[0]};
    }

    @Test
    void a1HappyJoinOfferAccept() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        ResponseEntity<Map> r = offerCall(c, o[0], "accept", o[1], slot(c, 10));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED");
        assertThat(scheduledAt(c, slot(c, 10))).isEqualTo(1);
    }

    @Test
    void a2a3a4ForeignTenantTokenStaffTokenAndNoTokenAreRefused() throws Exception {
        Clinic a = clinic(), b = clinic();
        String[] w = patient(a);
        // edge token minted for B used on A's path
        assertThat(join(a, b.edgeToken(), w[1], Map.of("doctorId", a.doctor().id().toString()), tomorrow(a)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        for (String verb : List.of("accept", "decline"))
            assertThat(offerCall(a, b.edgeToken(), UUID.randomUUID().toString(), verb, w[1], slot(a, 10)).getStatusCode()).as(verb).isEqualTo(HttpStatus.FORBIDDEN);
        // staff token on the internal route
        ResponseEntity<Map> staff = join(a, a.staffToken(), w[1], Map.of("doctorId", a.doctor().id().toString()), tomorrow(a));
        assertThat(staff.getStatusCode().is2xxSuccessful()).as("staff token must not use internal route: %s", staff.getStatusCode()).isFalse();
        // anonymous
        ResponseEntity<Map> anon = http.exchange(url(a.base() + "/waitlist"), HttpMethod.POST,
                new org.springframework.http.HttpEntity<>("{}", jsonHeaders()), Map.class);
        assertThat(anon.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(su().queryForObject("SELECT count(*) FROM waitlist_entries WHERE tenant_id = ?", Integer.class, a.tenant().id())).isZero();
    }

    private org.springframework.http.HttpHeaders jsonHeaders() {
        var h = new org.springframework.http.HttpHeaders();
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    @Test
    void a5JoinReplayWithSameIdempotencyKeyReturnsSameEntry() throws Exception {
        Clinic c = clinic();
        String[] w = patient(c);
        Map<String, Object> body = Map.of("patientRef", w[1], "doctorId", c.doctor().id().toString(), "date", tomorrow(c).toString());
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> r1 = exchange(c.base() + "/waitlist", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> r2 = exchange(c.base() + "/waitlist", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, body), Map.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getBody().get("waitlistEntryId")).isEqualTo(r1.getBody().get("waitlistEntryId"));
        assertThat(su().queryForObject("SELECT count(*) FROM waitlist_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void a6DeclineReplayThenAcceptAfterDeclineDoesNotBook() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        assertThat(offerCall(c, o[0], "decline", o[1], slot(c, 10)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(offerCall(c, o[0], "decline", o[1], slot(c, 10)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<Map> acc = offerCall(c, o[0], "accept", o[1], slot(c, 10));
        assertThat(acc.getStatusCode().is2xxSuccessful()).as("accept after decline: %s %s", acc.getStatusCode(), acc.getBody()).isFalse();
        assertThat(scheduledAt(c, slot(c, 10))).isZero();
    }

    @Test
    void a7a8WindowAndDateBoundaries() throws Exception {
        Clinic c = clinic();
        String doc = c.doctor().id().toString();
        String[] p = patient(c), q = patient(c), r = patient(c), s = patient(c), t = patient(c);
        assertThat(join(c, p[1], Map.of("doctorId", doc, "windowStart", "10:00:00", "windowEnd", "10:00:00"), tomorrow(c)).getStatusCode()).as("equal window").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, q[1], Map.of("doctorId", doc, "windowStart", "10:00:00"), tomorrow(c)).getStatusCode()).as("start only").isEqualTo(HttpStatus.CREATED);
        assertThat(join(c, r[1], Map.of("doctorId", doc, "windowEnd", "10:00:00"), tomorrow(c)).getStatusCode()).as("end only").isEqualTo(HttpStatus.CREATED);
        assertThat(join(c, s[1], Map.of("doctorId", doc), clock.today(c.tenant().id())).getStatusCode()).as("today").isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> far = join(c, t[1], Map.of("doctorId", doc), clock.today(c.tenant().id()).plusDays(400));
        assertThat(far.getStatusCode().is5xxServerError()).as("far future must not 500: %s", far.getBody()).isFalse();
        assertThat(join(c, t[1], Map.of("doctorId", doc), "9999-12-31").getStatusCode().is5xxServerError()).as("year 9999").isFalse();
    }

    @Test
    void a9WindowEndIsExclusive() throws Exception {
        Clinic c = clinic();
        String[] w = patient(c), booker = patient(c);
        String e = (String) join(c, w[1], Map.of("doctorId", c.doctor().id().toString(), "windowStart", "09:00:00", "windowEnd", "12:00:00"), tomorrow(c)).getBody().get("waitlistEntryId");
        cancel(c, book(c, booker[0], slot(c, 12)));
        assertThat(status(e)).as("12:00 is the exclusive end").isEqualTo("waiting");
        cancel(c, book(c, booker[0], slot(c, 9)));
        assertThat(status(e)).as("09:00 is the inclusive start").isEqualTo("offered");
    }

    @Test
    void a10JoinErrorsAreNeverFiveHundred() throws Exception {
        Clinic c = clinic();
        String[] w = patient(c);
        assertThat(join(c, w[1], Map.of("doctorId", UUID.randomUUID().toString()), tomorrow(c)).getStatusCode()).as("unknown doctor").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(join(c, w[1], Map.of("doctorId", c.doctor().id().toString()), null).getStatusCode()).as("missing date").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, w[1], Map.of("doctorId", c.doctor().id().toString()), "tomorrow").getStatusCode()).as("bad date").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, "", Map.of("doctorId", c.doctor().id().toString()), tomorrow(c)).getStatusCode()).as("blank ref").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, null, Map.of("doctorId", c.doctor().id().toString()), tomorrow(c)).getStatusCode()).as("no ref").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, "x".repeat(65), Map.of("doctorId", c.doctor().id().toString()), tomorrow(c)).getStatusCode()).as("65-char ref").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, w[1], Map.of("doctorId", "not-a-uuid"), tomorrow(c)).getStatusCode()).as("bad doctor uuid").isEqualTo(HttpStatus.BAD_REQUEST);
        // a doctor of another clinic
        Clinic other = clinic();
        assertThat(join(c, w[1], Map.of("doctorId", other.doctor().id().toString()), tomorrow(c)).getStatusCode()).as("foreign doctor").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void a11AcceptErrorsAreNeverFiveHundredAndNeverBook() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        assertThat(offerCall(c, o[0], "accept", o[1], slot(c, 11)).getStatusCode()).as("wrong slot").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(offerCall(c, o[0], "accept", o[1], "not-an-instant").getStatusCode()).as("malformed slot").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(offerCall(c, o[0], "accept", o[1], null).getStatusCode()).as("no slot").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(offerCall(c, UUID.randomUUID().toString(), "accept", o[1], slot(c, 10)).getStatusCode()).as("unknown entry").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(offerCall(c, "not-a-uuid", "accept", o[1], slot(c, 10)).getStatusCode().is5xxServerError()).as("bad entry uuid").isFalse();
        assertThat(scheduledAt(c, slot(c, 11))).isZero();
    }

    @Test
    void a12AnEntryCancelledByTheDeskCannotThenTakeAnOpenOffer() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        ResponseEntity<Map> del = exchange("/v1/waitlist/" + o[0], HttpMethod.DELETE, authed(c.staffToken()), Map.class);
        assertThat(del.getStatusCode().is2xxSuccessful()).as("desk removes the entry: %s", del.getStatusCode()).isTrue();
        ResponseEntity<Map> acc = offerCall(c, o[0], "accept", o[1], slot(c, 10));
        int booked = su().queryForObject("SELECT count(*) FROM appointments WHERE doctor_id = ? AND patient_id = ?::uuid AND status = 'scheduled'", Integer.class, c.doctor().id(), o[2]);
        assertThat(acc.getStatusCode().is2xxSuccessful() || booked > 0).as("cancelled entry accepted an offer: %s %s booked=%d status=%s", acc.getStatusCode(), acc.getBody(), booked, status(o[0])).isFalse();
    }

    @Test
    void a13SlotTakenByTheDeskBeforeAcceptNeverDoubleBooks() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        String other = patient(c)[0];
        ResponseEntity<Map> deskTry = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of(
                "doctorId", c.doctor().id().toString(), "patientId", other, "startTime", slot(c, 10).toString())), Map.class);
        assertThat(deskTry.getStatusCode()).as("desk may not take a slot on offer").isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> acc = offerCall(c, o[0], "accept", o[1], slot(c, 10));
        assertThat(scheduledAt(c, slot(c, 10))).as("double booking: accept=%s %s", acc.getStatusCode(), acc.getBody()).isEqualTo(1);
        assertThat(acc.getStatusCode().is5xxServerError()).as("accept status %s", acc.getStatusCode()).isFalse();
    }

    @Test
    void a14a15OwnershipOfAnOfferAndTheMissingRefCase() throws Exception {
        Clinic c = clinic();
        String[] o = offered(c, 10);
        String[] intruder = patient(c);
        assertThat(offerCall(c, o[0], "decline", intruder[1], slot(c, 10)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(o[0])).as("intruder decline must not touch the offer").isEqualTo("offered");
        assertThat(offerCall(c, o[0], "accept", intruder[1], slot(c, 10)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // A14: patientRef omitted -> ownership check skipped. Record, do not assert a product choice.
        ResponseEntity<Map> noRef = offerCall(c, o[0], "accept", null, slot(c, 10));
        System.out.println("QAB A14 accept without patientRef -> " + noRef.getStatusCode());
    }

    @Test
    void a16ResponsesCarryNoNameOrPhone() throws Exception {
        Clinic c = clinic();
        String[] w = patient(c), booker = patient(c);
        ResponseEntity<Map> j = join(c, w[1], Map.of("doctorId", c.doctor().id().toString()), tomorrow(c));
        cancel(c, book(c, booker[0], slot(c, 10)));
        ResponseEntity<Map> a = offerCall(c, j.getBody().get("waitlistEntryId").toString(), "accept", w[1], slot(c, 10));
        for (Object body : List.of(j.getBody(), a.getBody())) {
            String s = String.valueOf(body);
            assertThat(s).doesNotContain("QaB Waiter").doesNotContain(w[2].substring(3));
        }
    }
}
