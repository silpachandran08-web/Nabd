package com.nabd.hms.clinical;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-059: identity and consent checks gate the partner room; the patient opens a secure link that shows the doctor's registration and a
 * device check first; recording is asked of the partner only with consent; the call's start, end, duration and modality sit on the visit.
 * The partner is the mock adapter (no network).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln059TeleconsultApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired TeleVideoProvider provider;
    @Autowired PublicTeleController publicController;

    private record Visit(SeededTenant t, SeededStaff doctor, String token, String entry, String patient) {
    }

    private static String phone() {
        return "+9198" + (10000000 + SEQ.incrementAndGet());
    }

    private Visit visit() {
        SeededTenant t = seedTenant();
        UUID role = seedRole(t.id(), "Doctor " + SEQ.incrementAndGet(), false, fullGrant("clinical"), fullGrant("queue"), fullGrant("patients"));
        SeededStaff doc = ClinicianFixture.licensed(seedStaff(t, role, "doc" + SEQ.incrementAndGet() + "@cln059.test", phone(), false));
        String token = loginAndGetAccessToken(doc);
        int n = SEQ.incrementAndGet();
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Tele" + Integer.toString(n, 36) + " Zq" + UUID.randomUUID().toString().substring(0, 6),
                "phone", phone(), "dob", "1985-0" + (1 + n % 9) + "-1" + (n % 9), "gender", "female")), Map.class);
        assertThat(p.getStatusCode()).as("patient: %s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        String patient = (String) p.getBody().get("id");
        ResponseEntity<Map> v = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", doc.id().toString())), Map.class);
        assertThat(v.getStatusCode()).as("check-in: %s", v.getBody()).isEqualTo(HttpStatus.CREATED);
        return new Visit(t, doc, token, (String) v.getBody().get("id"), patient);
    }

    /** Makes the visit a paid, patient-booked video consultation starting at {@code startsAt}. */
    private void book(Visit v, Instant startsAt) {
        UUID appt = UUID.randomUUID();
        inTenantTx(v.t().id(), () -> {
            jdbc.update("INSERT INTO appointments (id, tenant_id, patient_id, doctor_id, start_time, end_time) VALUES (?,?,?::uuid,?,?,?)", appt, v.t().id(), v.patient(), v.doctor().id(),
                    java.sql.Timestamp.from(startsAt), java.sql.Timestamp.from(startsAt.plus(15, ChronoUnit.MINUTES)));
            jdbc.update("UPDATE queue_entries SET appointment_id = ? WHERE tenant_id = ? AND id = ?::uuid", appt, v.t().id(), v.entry());
            jdbc.update("INSERT INTO teleconsult_visits (tenant_id, appointment_id, patient_id, doctor_id, starts_at, fee_minor, currency, state) VALUES (?,?,?::uuid,?,?,50000,'INR','paid')",
                    v.t().id(), appt, v.patient(), v.doctor().id(), java.sql.Timestamp.from(startsAt));
        });
    }

    private static Map<String, Object> checks(String consent, boolean recording, String modality, String idType) {
        Map<String, Object> id = idType == null ? Map.of("method", "photo_id") : Map.of("method", "photo_id", "idType", idType);
        return Map.of("identityVerified", id, "consent", consent, "recordingConsent", recording, "modality", modality);
    }

    private ResponseEntity<Map> putChecks(Visit v, Map<String, Object> body) {
        return exchange("/v1/clinical/teleconsults/" + v.entry() + "/checks", HttpMethod.PUT, authedJsonBody(v.token(), body), Map.class);
    }

    private ResponseEntity<Map> post(Visit v, String suffix) {
        return exchange("/v1/clinical/teleconsults/" + v.entry() + suffix, HttpMethod.POST, authed(v.token()), Map.class);
    }

    private ResponseEntity<Map> publicGet(String path) {
        return exchange("/v1/public/tele/" + path, HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class);
    }

    private String linkToken(Visit v) {
        ResponseEntity<Map> r = post(v, "/link");
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return ((String) r.getBody().get("path")).substring("/tele/".length());
    }

    private Map<String, Object> row(Visit v) {
        return inTenantTx(v.t().id(), () -> jdbc.queryForMap("SELECT * FROM teleconsult_sessions WHERE queue_entry_id = ?::uuid", v.entry()));
    }

    private int count(Visit v, String sql, Object... args) {
        return inTenantTx(v.t().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    // AC2 + AC3: no room until identity (with ID type for a first consult) and consent are on record
    @Test
    void startIsRefusedUntilChecksAreRecorded() {
        Visit v = visit();
        ResponseEntity<Map> early = post(v, "/room");
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(early.getBody().get("type"))).endsWith("/CHECKS_INCOMPLETE");

        ResponseEntity<Map> noId = putChecks(v, checks("explicit", false, "video", null));
        assertThat(noId.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(noId.getBody().get("type"))).endsWith("/ID_TYPE_REQUIRED");
        assertThat(post(v, "/room").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // a doctor-initiated visit (no paid booking) cannot claim implied consent
        ResponseEntity<Map> implied = putChecks(v, checks("implied_patient_initiated", false, "video", "aadhaar"));
        assertThat(implied.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(implied.getBody().get("type"))).endsWith("/CONSENT_EXPLICIT_REQUIRED");
        assertThat(post(v, "/room").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Map> ok = putChecks(v, checks("explicit", false, "video", "aadhaar"));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("checksComplete")).isEqualTo(true);
        ResponseEntity<Map> room = post(v, "/room");
        assertThat(room.getStatusCode()).as("%s", room.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((String) room.getBody().get("doctorJoinUrl")).startsWith("https://video.mock.invalid/");
        assertThat(count(v, "SELECT count(*) FROM audit_log WHERE action IN ('teleconsult.checks_recorded','teleconsult.started') AND entity_id = ?::uuid", row(v).get("id").toString())).isEqualTo(2);
        // the room call is idempotent: same room, no second start
        ResponseEntity<Map> again = post(v, "/room");
        assertThat(again.getBody().get("roomRef")).isEqualTo(room.getBody().get("roomRef"));
        assertThat(count(v, "SELECT count(*) FROM audit_log WHERE action = 'teleconsult.started' AND entity_id = ?::uuid", row(v).get("id").toString())).isEqualTo(1);
    }

    // AC3: a visit the patient booked and paid records implied consent with the booking reference
    @Test
    void patientBookedVisitRecordsImpliedConsentWithBookingRef() {
        Visit v = visit();
        book(v, Instant.now().plus(1, ChronoUnit.HOURS));
        ResponseEntity<Map> ok = putChecks(v, checks("implied_patient_initiated", false, "audio", "passport"));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, Object> r = row(v);
        assertThat(r.get("consent_kind")).isEqualTo("implied_patient_initiated");
        assertThat(r.get("booking_ref")).isNotNull();
        assertThat(r.get("modality")).isEqualTo("audio");
    }

    // AC4: recording is asked of the partner only with the patient's consent, in the clinic's region
    @Test
    void recordingStaysOffWithoutConsent() {
        TeleVideoProviders.Mock mock = (TeleVideoProviders.Mock) provider;
        Visit off = visit();
        putChecks(off, checks("explicit", false, "video", "aadhaar"));
        String refOff = (String) post(off, "/room").getBody().get("roomRef");
        assertThat(mock.asked(refOff)).isEqualTo(new TeleVideoProviders.Mock.Asked("IN", false));

        Visit on = visit();
        putChecks(on, checks("explicit", true, "video", "aadhaar"));
        String refOn = (String) post(on, "/room").getBody().get("roomRef");
        assertThat(mock.asked(refOn)).isEqualTo(new TeleVideoProviders.Mock.Asked("IN", true));
        assertThat(row(on).get("recording_consent")).isEqualTo(true);
    }

    // AC1: the secure link shows the doctor's name and registration, then a device check, then the join link 10 minutes before the start
    @Test
    void patientLinkShowsDoctorThenDeviceCheckThenJoin() {
        Visit v = visit();
        book(v, Instant.now().plus(3, ChronoUnit.HOURS));
        String token = linkToken(v);
        ResponseEntity<Map> early = publicGet(token);
        assertThat(early.getStatusCode()).as("%s", early.getBody()).isEqualTo(HttpStatus.OK);
        Map doctor = (Map) early.getBody().get("doctor");
        assertThat((String) doctor.get("registrationNo")).startsWith("TEST REG");
        assertThat(doctor.get("name")).isNotNull();
        assertThat(early.getBody().get("state")).isEqualTo("too_early");
        assertThat(early.getBody().get("joinUrl")).isNull();

        // 5 minutes before the start: open, but the doctor has not started
        inTenantTx(v.t().id(), () -> jdbc.update("UPDATE teleconsult_sessions SET starts_at = ? WHERE queue_entry_id = ?::uuid", java.sql.Timestamp.from(Instant.now().plus(5, ChronoUnit.MINUTES)), v.entry()));
        assertThat(publicGet(token).getBody().get("state")).isEqualTo("waiting_for_doctor");

        putChecks(v, checks("implied_patient_initiated", false, "video", "aadhaar"));
        post(v, "/room");
        ResponseEntity<Map> dc = publicGet(token);
        assertThat(dc.getBody().get("state")).isEqualTo("device_check");
        assertThat(dc.getBody().get("joinUrl")).isNull();

        assertThat(exchange("/v1/public/tele/" + token + "/device-check", HttpMethod.POST, new HttpEntity<>(new HttpHeaders()), Void.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<Map> ready = publicGet(token);
        assertThat(ready.getBody().get("state")).isEqualTo("ready");
        assertThat((String) ready.getBody().get("joinUrl")).contains("role=patient");
    }

    @Test
    void unknownForgedAndExpiredLinks() {
        Visit v = visit();
        String token = linkToken(v);
        assertThat(publicGet(v.t().id() + ".nope").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(publicGet("garbage").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // another clinic's id on a real random part finds nothing
        String forged = UUID.randomUUID() + token.substring(token.indexOf('.'));
        assertThat(publicGet(forged).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        inTenantTx(v.t().id(), () -> jdbc.update("UPDATE teleconsult_sessions SET link_expires_at = ? WHERE queue_entry_id = ?::uuid", java.sql.Timestamp.from(Instant.now().minusSeconds(5)), v.entry()));
        ResponseEntity<Map> gone = publicGet(token);
        assertThat(gone.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(String.valueOf(gone.getBody().get("type"))).endsWith("/LINK_EXPIRED");
        // only the hash is stored
        assertThat(row(v).get("link_hash")).isInstanceOf(byte[].class);
    }

    // AC5: start, end, duration, modality and checks are on the visit record; ending twice sends one event
    @Test
    void endedCallIsOnTheVisitAndPublishesOneEvent() {
        Visit v = visit();
        assertThat(post(v, "/end").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        putChecks(v, checks("explicit", false, "text", "aadhaar"));
        assertThat(post(v, "/end").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        post(v, "/room");
        inTenantTx(v.t().id(), () -> jdbc.update("UPDATE teleconsult_sessions SET started_at = ? WHERE queue_entry_id = ?::uuid", java.sql.Timestamp.from(Instant.now().minusSeconds(600)), v.entry()));
        ResponseEntity<Map> end = post(v, "/end");
        assertThat(end.getStatusCode()).as("%s", end.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) end.getBody().get("durationSeconds")).intValue()).isBetween(595, 700);
        assertThat(post(v, "/end").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(v, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'clinical.teleconsult.ended.v1'", v.t().id())).isEqualTo(1);

        ResponseEntity<Map> view = exchange("/v1/clinical/teleconsults/" + v.entry(), HttpMethod.GET, authed(v.token()), Map.class);
        assertThat(view.getStatusCode()).as("%s", view.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(view.getBody().get("modality")).isEqualTo("text");
        assertThat(view.getBody().get("startedAt")).isNotNull();
        assertThat(view.getBody().get("endedAt")).isNotNull();
        assertThat(view.getBody().get("checksComplete")).isEqualTo(true);
        // checks are frozen once the call started; a new room is refused after it ends
        assertThat(putChecks(v, checks("explicit", true, "video", "aadhaar")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(post(v, "/room").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // only the visit's doctor (or an approver) runs the call
    @Test
    void anotherDoctorCannotRunTheCall() {
        Visit v = visit();
        UUID role = seedRole(v.t().id(), "Other doctor", false, new com.nabd.hms.common.ModuleGrant("clinical", true, true, true, false, false, false, false), fullGrant("queue"), fullGrant("patients"));
        SeededStaff other = ClinicianFixture.licensed(seedStaff(v.t(), role, "other" + SEQ.incrementAndGet() + "@cln059.test", phone(), false));
        String t2 = loginAndGetAccessToken(other);
        ResponseEntity<Map> r = exchange("/v1/clinical/teleconsults/" + v.entry() + "/checks", HttpMethod.PUT, authedJsonBody(t2, checks("explicit", false, "video", "aadhaar")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // another clinic's doctor cannot see or touch this clinic's session (RLS)
    @Test
    void otherClinicCannotReadTheSession() {
        Visit v = visit();
        putChecks(v, checks("explicit", false, "video", "aadhaar"));
        Visit other = visit();
        ResponseEntity<Map> r = exchange("/v1/clinical/teleconsults/" + v.entry(), HttpMethod.GET, authed(other.token()), Map.class);
        assertThat(r.getStatusCode().is4xxClientError()).isTrue();
        assertThat(inTenantTx(other.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM teleconsult_sessions WHERE queue_entry_id = ?::uuid", Integer.class, v.entry()))).isZero();
    }
}
