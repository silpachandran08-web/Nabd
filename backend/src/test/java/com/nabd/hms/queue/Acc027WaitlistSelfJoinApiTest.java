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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-027: patients join the waitlist from chat (doctor or specialty-day scope) and freed slots are offered, taken first-accept-wins, declined or lapsed. */
class Acc027WaitlistSelfJoinApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;
    @Autowired WaitlistExpiryJob expiryJob;

    private int seq = 0;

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
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "d" + t.slug() + "@a.com", "+9197" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(doctor);
        LocalDate day = clinicClock.today(t.id()).plusDays(1);
        exchange("/v1/doctors/" + doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", day.getDayOfWeek().getValue() % 7, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        return new Clinic(t, doctor, token, InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private Instant slot(Clinic c, int hour) {
        return clinicClock.today(c.tenant().id()).plusDays(1).atTime(hour, 0).atZone(clinicClock.zone(c.tenant().id())).toInstant();
    }

    /** Registers a patient and returns {id, patientRef} (the Edge only ever sees the ref). */
    private String[] patient(Clinic c) throws Exception {
        int n = seq++;
        String phone = "+9198" + String.format("%08d", 20000000 + n * 7919 % 70000000 + c.tenant().id().hashCode() % 1000 * 0);
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("name", "Waiter" + n, "phone", phone,
                "dob", LocalDate.of(1950, 1, 1).plusDays(n * 61L).toString(), "gender", "male")), Map.class);
        assertThat(r.getStatusCode()).as("register: %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.replaceAll("\\D", "").getBytes(StandardCharsets.UTF_8)));
        List<Map<String, Object>> members = (List<Map<String, Object>>) exchange(c.base() + "/households/" + hash, HttpMethod.GET, authed(c.edgeToken()), Map.class).getBody().get("members");
        return new String[]{(String) r.getBody().get("id"), (String) members.get(0).get("patientRef")};
    }

    private ResponseEntity<Map> join(Clinic c, String ref, Map<String, Object> scope, LocalDate date) {
        Map<String, Object> body = new LinkedHashMap<>(scope);
        body.put("patientRef", ref);
        body.put("date", date.toString());
        return exchange(c.base() + "/waitlist", HttpMethod.POST, authedJsonBody(c.edgeToken(), body), Map.class);
    }

    private ResponseEntity<Map> offerCall(Clinic c, String entryId, String verb, String ref, Instant slot) {
        return exchange(c.base() + "/waitlist/offers/" + entryId + "/" + verb, HttpMethod.POST, authedJsonBody(c.edgeToken(), Map.of("slotStart", slot.toString(), "patientRef", ref)), Map.class);
    }

    private String book(Clinic c, String patientId, Instant start) {
        ResponseEntity<Map> r = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of(
                "doctorId", c.doctor().id().toString(), "patientId", patientId, "startTime", start.toString())), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private void cancel(Clinic c, String appointmentId) {
        assertThat(exchange("/v1/appointments/" + appointmentId + "/cancel", HttpMethod.POST,
                authedJsonBody(c.staffToken(), Map.of("reasonCode", "illness")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private String statusInDb(String entryId) {
        return su().queryForObject("SELECT status FROM waitlist_entries WHERE id = ?::uuid", String.class, entryId);
    }

    private int events(Clinic c, String type) {
        return su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND ce_type = ?", Integer.class, c.tenant().id(), type);
    }

    private String specialty(Clinic c) {
        String code = su().queryForObject("SELECT code FROM specialty_profiles LIMIT 1", String.class);
        su().update("INSERT INTO staff_specialty_profiles (tenant_id, staff_id, code, is_primary, assigned_by) VALUES (?,?,?,true,?) ON CONFLICT DO NOTHING", c.tenant().id(), c.doctor().id(), code, c.doctor().id());
        return code;
    }

    @Test
    void joinForADoctorAndWindowCreatesAChatEntryWithPositionAndDuplicateIs409() throws Exception {
        Clinic c = clinic();
        String[] p1 = patient(c), p2 = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        Map<String, Object> scope = Map.of("doctorId", c.doctor().id().toString(), "windowStart", "09:00:00", "windowEnd", "12:00:00");
        ResponseEntity<Map> a = join(c, p1[1], scope, day);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(a.getBody()).containsEntry("position", 1);
        assertThat(join(c, p2[1], scope, day).getBody()).containsEntry("position", 2);
        ResponseEntity<Map> dup = join(c, p1[1], scope, day);
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dup.getBody()).containsEntry("code", "ALREADY_ON_WAITLIST");
        // the desk panel lists it with its channel
        List<Map<String, Object>> list = exchange("/v1/waitlist?doctorId=" + c.doctor().id(), HttpMethod.GET, authed(c.staffToken()), List.class).getBody();
        assertThat(list).extracting(e -> e.get("channel")).containsOnly("chat");
        assertThat(list.get(0)).containsEntry("scope", "doctor");
    }

    @Test
    void joinValidationRejectsPastDayBothOrNeitherScopeAndUnknownRef() throws Exception {
        Clinic c = clinic();
        String[] p = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        assertThat(join(c, p[1], Map.of("doctorId", c.doctor().id().toString()), day.minusDays(2)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, p[1], Map.of(), day).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, p[1], Map.of("doctorId", c.doctor().id().toString(), "specialtyCode", "x"), day).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(c, "no-such-ref", Map.of("doctorId", c.doctor().id().toString()), day).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(join(c, p[1], Map.of("doctorId", c.doctor().id().toString(), "windowStart", "12:00:00", "windowEnd", "09:00:00"), day).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aFreedSlotInTheWindowIsOfferedToTheFirstEligibleEntryOnlyAndOutsideTheWindowNobody() throws Exception {
        Clinic c = clinic();
        String[] early = patient(c), late = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        String eMorning = (String) join(c, early[1], Map.of("doctorId", c.doctor().id().toString(), "windowStart", "09:00:00", "windowEnd", "12:00:00"), day).getBody().get("waitlistEntryId");
        String eAfternoon = (String) join(c, late[1], Map.of("doctorId", c.doctor().id().toString(), "windowStart", "13:00:00", "windowEnd", "17:00:00"), day).getBody().get("waitlistEntryId");
        String a = book(c, booker[0], slot(c, 15));
        cancel(c, a); // 15:00: only the afternoon entry fits, though the morning one joined first
        assertThat(statusInDb(eMorning)).isEqualTo("waiting");
        assertThat(statusInDb(eAfternoon)).isEqualTo("offered");
        assertThat(events(c, "scheduling.waitlist.offer_made.v1")).isEqualTo(1);
        String b = book(c, booker[0], slot(c, 20));
        cancel(c, b); // 20:00 is in nobody's window
        assertThat(events(c, "scheduling.waitlist.offer_made.v1")).isEqualTo(1);
    }

    @Test
    void takingTheOfferBooksAfterCommitReplaysTheSameBookingAndFiresTheAcceptedEvent() throws Exception {
        Clinic c = clinic();
        String[] w = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        String entry = (String) join(c, w[1], Map.of("doctorId", c.doctor().id().toString(), "windowStart", "09:00:00", "windowEnd", "12:00:00"), day).getBody().get("waitlistEntryId");
        Instant slot = slot(c, 10);
        cancel(c, book(c, booker[0], slot));
        ResponseEntity<Map> r = offerCall(c, entry, "accept", w[1], slot);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED");
        String appt = (String) r.getBody().get("appointmentId");
        assertThat(su().queryForObject("SELECT patient_id::text FROM appointments WHERE id = ?::uuid AND status = 'scheduled'", String.class, appt)).isEqualTo(w[0]);
        assertThat(statusInDb(entry)).isEqualTo("booked");
        assertThat(events(c, "scheduling.waitlist.offer_accepted.v1")).isEqualTo(1);
        assertThat(offerCall(c, entry, "accept", w[1], slot).getBody()).containsEntry("appointmentId", appt); // replay, no second booking
        assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE doctor_id = ? AND start_time = ? AND status = 'scheduled'", Integer.class, c.doctor().id(), java.sql.Timestamp.from(slot))).isEqualTo(1);
        // someone else's ref cannot take it
        assertThat(offerCall(c, entry, "accept", patient(c)[1], slot).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anExpiredOfferIs410AndTheSlotPassesToTheNextPatient() throws Exception {
        Clinic c = clinic();
        String[] w1 = patient(c), w2 = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        Map<String, Object> scope = Map.of("doctorId", c.doctor().id().toString());
        String e1 = (String) join(c, w1[1], scope, day).getBody().get("waitlistEntryId");
        String e2 = (String) join(c, w2[1], scope, day).getBody().get("waitlistEntryId");
        Instant slot = slot(c, 10);
        cancel(c, book(c, booker[0], slot));
        assertThat(statusInDb(e1)).isEqualTo("offered");
        assertThat(statusInDb(e2)).isEqualTo("waiting");
        su().update("UPDATE waitlist_entries SET offer_expires_at = now() - interval '1 minute' WHERE id = ?::uuid", e1); // clock-injected expiry
        su().update("UPDATE waitlist_offers SET expires_at = now() - interval '1 minute' WHERE waitlist_entry_id = ?::uuid", e1);
        ResponseEntity<Map> late = offerCall(c, e1, "accept", w1[1], slot);
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(late.getBody()).containsEntry("code", "OFFER_EXPIRED");
        expiryJob.runOnce();
        assertThat(statusInDb(e1)).isEqualTo("expired");
        assertThat(statusInDb(e2)).isEqualTo("offered");
        assertThat(events(c, "scheduling.waitlist.offer_made.v1")).isEqualTo(2);
        assertThat(offerCall(c, e2, "accept", w2[1], slot).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void decliningKeepsThePatientWaitingAndOffersTheSlotOnWithoutOfferingItBack() throws Exception {
        Clinic c = clinic();
        String[] w1 = patient(c), w2 = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        Map<String, Object> scope = Map.of("doctorId", c.doctor().id().toString());
        String e1 = (String) join(c, w1[1], scope, day).getBody().get("waitlistEntryId");
        String e2 = (String) join(c, w2[1], scope, day).getBody().get("waitlistEntryId");
        Instant slot = slot(c, 10);
        cancel(c, book(c, booker[0], slot));
        assertThat(offerCall(c, e1, "decline", w1[1], slot).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusInDb(e1)).isEqualTo("waiting");
        assertThat(statusInDb(e2)).isEqualTo("offered");
        cancel(c, book(c, booker[0], slot(c, 11))); // a later slot is offered to the still-waiting e1 (e2 holds a live offer)
        assertThat(statusInDb(e1)).isEqualTo("offered");
    }

    @Test
    void dayScopeEntryMatchesAnyDoctorOfTheSpecialtyAndBooksWithTheFreedDoctor() throws Exception {
        Clinic c = clinic();
        String code = specialty(c);
        String[] w = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        String entry = (String) join(c, w[1], Map.of("specialtyCode", code), day).getBody().get("waitlistEntryId");
        Instant slot = slot(c, 10);
        cancel(c, book(c, booker[0], slot));
        assertThat(statusInDb(entry)).isEqualTo("offered");
        // the desk list shows the day entry under the doctor
        List<Map<String, Object>> list = exchange("/v1/waitlist?doctorId=" + c.doctor().id(), HttpMethod.GET, authed(c.staffToken()), List.class).getBody();
        assertThat(list).extracting(e -> e.get("scope")).contains("day");
        ResponseEntity<Map> r = offerCall(c, entry, "accept", w[1], slot);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT doctor_id FROM appointments WHERE id = ?::uuid", UUID.class, r.getBody().get("appointmentId"))).isEqualTo(c.doctor().id());
    }

    @Test
    void anotherSpecialtyDoesNotMatch() throws Exception {
        Clinic c = clinic();
        specialty(c);
        String[] w = patient(c), booker = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        String entry = (String) join(c, w[1], Map.of("specialtyCode", "no_such_specialty"), day).getBody().get("waitlistEntryId");
        cancel(c, book(c, booker[0], slot(c, 10)));
        assertThat(statusInDb(entry)).isEqualTo("waiting");
    }

    @Test
    void broadcastModeThreeSimultaneousAcceptsMakeExactlyOneBookingAndTheOthersAreToldTakenAndKeepWaiting() throws Exception {
        Clinic c = clinic();
        // broadcast: offer to the top 3 (clinic switch is app.waitlist.offer-fanout; the service reads it at construction, so flip the field)
        org.springframework.test.util.ReflectionTestUtils.setField(waitlistService, "offerFanout", 3);
        try {
            List<String[]> ws = new ArrayList<>();
            List<String> entries = new ArrayList<>();
            LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
            for (int i = 0; i < 3; i++) {
                String[] w = patient(c);
                ws.add(w);
                entries.add((String) join(c, w[1], Map.of("doctorId", c.doctor().id().toString()), day).getBody().get("waitlistEntryId"));
            }
            String[] fourth = patient(c), booker = patient(c);
            String e4 = (String) join(c, fourth[1], Map.of("doctorId", c.doctor().id().toString()), day).getBody().get("waitlistEntryId");
            Instant slot = slot(c, 10);
            cancel(c, book(c, booker[0], slot));
            assertThat(entries).allSatisfy(e -> assertThat(statusInDb(e)).isEqualTo("offered"));
            assertThat(statusInDb(e4)).as("only the top 3 are asked").isEqualTo("waiting");
            assertThat(events(c, "scheduling.waitlist.offer_made.v1")).isEqualTo(3);

            ExecutorService pool = Executors.newFixedThreadPool(3);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<Map>>> results = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                int k = i;
                Callable<ResponseEntity<Map>> t = () -> {
                    go.await();
                    return offerCall(c, entries.get(k), "accept", ws.get(k)[1], slot);
                };
                results.add(pool.submit(t));
            }
            go.countDown();
            List<ResponseEntity<Map>> rs = new ArrayList<>();
            for (Future<ResponseEntity<Map>> f : results) rs.add(f.get());
            pool.shutdown();
            assertThat(rs.stream().filter(r -> r.getStatusCode() == HttpStatus.OK)).hasSize(1);
            assertThat(rs.stream().filter(r -> r.getStatusCode() == HttpStatus.CONFLICT)).as(rs.stream().map(r -> r.getStatusCode() + " " + r.getBody()).toList().toString()).hasSize(2)
                    .allSatisfy(r -> assertThat(r.getBody()).containsEntry("code", "OFFER_TAKEN"));
            assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE doctor_id = ? AND start_time = ? AND status = 'scheduled'", Integer.class, c.doctor().id(), java.sql.Timestamp.from(slot))).isEqualTo(1);
            assertThat(entries.stream().filter(e -> "booked".equals(statusInDb(e)))).hasSize(1);
            assertThat(entries.stream().filter(e -> "waiting".equals(statusInDb(e)))).as("losers keep their place").hasSize(2);
            assertThat(su().queryForObject("SELECT count(*) FROM waitlist_offers WHERE tenant_id = ? AND slot_start = ? AND status = 'accepted'", Integer.class, c.tenant().id(), java.sql.Timestamp.from(slot))).isEqualTo(1);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(waitlistService, "offerFanout", 1);
        }
    }

    @Test
    void theDatabaseAllowsOnlyOneAcceptedOfferPerSlot() throws Exception {
        Clinic c = clinic();
        String[] w1 = patient(c), w2 = patient(c);
        LocalDate day = clinicClock.today(c.tenant().id()).plusDays(1);
        String e1 = (String) join(c, w1[1], Map.of("doctorId", c.doctor().id().toString()), day).getBody().get("waitlistEntryId");
        String e2 = (String) join(c, w2[1], Map.of("doctorId", c.doctor().id().toString()), day).getBody().get("waitlistEntryId");
        Instant slot = slot(c, 10);
        String sql = "INSERT INTO waitlist_offers (tenant_id, waitlist_entry_id, doctor_id, slot_start, status, expires_at) VALUES (?,?::uuid,?,?, 'accepted', now() + interval '1 hour')";
        su().update(sql, c.tenant().id(), e1, c.doctor().id(), java.sql.Timestamp.from(slot));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> su().update(sql, c.tenant().id(), e2, c.doctor().id(), java.sql.Timestamp.from(slot)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    @Autowired WaitlistService waitlistService;

    @Test
    void waitlistOffersAreInvisibleToAnotherTenant() throws Exception {
        Clinic a = clinic(), b = clinic();
        String[] w = patient(a), booker = patient(a);
        String e = (String) join(a, w[1], Map.of("doctorId", a.doctor().id().toString()), clinicClock.today(a.tenant().id()).plusDays(1)).getBody().get("waitlistEntryId");
        cancel(a, book(a, booker[0], slot(a, 10)));
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM waitlist_offers", Integer.class))).isZero();
        assertThat(inTenantTx(a.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM waitlist_offers", Integer.class))).isEqualTo(1);
        assertThat(offerCall(b, e, "accept", w[1], slot(a, 10)).getStatusCode().is4xxClientError()).isTrue();
    }
}
