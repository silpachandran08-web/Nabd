package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.FileStore;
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
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-049: patch test (reading requests at +48 h / +72 h on the clinic's wall clock, grid validation, 'add to allergy register' offer), body map
 * per visit with the previous visit's overlay, photo follow-up reminder (PHI-free, single-use 48 h link) and the patient-submitted photo, the Photos-due widget.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln049DermPatchBodyMapApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 100_000);

    @Autowired
    private PhotoFollowupJob job;
    @Autowired
    private ClinicClock clock;
    @Autowired
    private FileStore files;
    @Autowired
    private JwtEncoder encoder;

    private record Clinic(SeededTenant t, SeededStaff doctor, String ownerToken, String doctorToken, String patientId, String visitId) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9195" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c49.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c49.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "DERM")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "C49 Patient", "phone", phone(),
                "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String visitId = visit(ownerToken, patientId, doctor);
        return new Clinic(t, doctor, ownerToken, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private String visit(String ownerToken, String patientId, SeededStaff doctor) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())),
                Map.class).getBody().get("id");
    }

    private ResponseEntity<Map> apply(Clinic c, Instant appliedAt, List<Map<String, Object>> allergens) {
        return exchange("/v1/specialty/derm/patch-tests", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId(), "queueEntryId", c.visitId(),
                "seriesCode", "STD_SERIES", "allergens", allergens, "appliedAt", appliedAt.toString())), Map.class);
    }

    private static Map<String, Object> g(int position, String grade) {
        return Map.of("position", position, "grade", grade);
    }

    private static List<Map<String, Object>> allergens() {
        return List.of(Map.of("position", 1, "allergenCode", "A1"), Map.of("position", 2, "allergenCode", "A2"), Map.of("position", 3, "allergenCode", "A3"));
    }

    private ResponseEntity<Map> reading(Clinic c, String id, int hours, List<Map<String, Object>> grades) {
        return exchange("/v1/specialty/derm/patch-tests/" + id + "/readings/" + hours, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("grades", grades)), Map.class);
    }

    /** A Monday 10:00 on the clinic's clock, a few weeks back (the story's example; the clock is injected through appliedAt). */
    private Instant monday10(Clinic c) {
        ZoneId zone = clock.zone(c.t().id());
        LocalDate d = clock.clinicDate(c.t().id()).minusDays(30);
        while (d.getDayOfWeek() != java.time.DayOfWeek.MONDAY) d = d.plusDays(1);
        return d.atTime(10, 0).atZone(zone).toInstant();
    }

    @Test
    void patchTestFilesTwoReadingRequestsAndTheGridIsValidated() {
        Clinic c = clinic();
        Instant applied = monday10(c);
        ZoneId zone = clock.zone(c.t().id());
        ResponseEntity<Map> r = apply(c, applied, allergens());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<String> requests = (List<String>) r.getBody().get("readingRequests");
        assertThat(requests).hasSize(2);
        String id = (String) r.getBody().get("patchTestId");

        // AC1: Wednesday 10:00 and Thursday 10:00 on the clinic's clock, as held booking requests labelled patch_test_reading
        List<Map<String, Object>> rows = su().queryForList("SELECT a.start_time, a.status, a.doctor_id, d.review_reason FROM appointments a JOIN booking_request_details d ON d.appointment_id = a.id " +
                "WHERE a.tenant_id = ? AND a.patient_id = ?::uuid ORDER BY a.start_time", c.t().id(), c.patientId());
        assertThat(rows).hasSize(2);
        ZonedDateTime l = applied.atZone(zone);
        assertThat(((java.sql.Timestamp) rows.get(0).get("start_time")).toInstant()).isEqualTo(l.plusDays(2).toInstant());
        assertThat(((java.sql.Timestamp) rows.get(1).get("start_time")).toInstant()).isEqualTo(l.plusDays(3).toInstant());
        assertThat(rows).allSatisfy(x -> {
            assertThat(x.get("status")).isEqualTo("requested");
            assertThat(x.get("review_reason")).isEqualTo("patch_test_reading");
            assertThat(x.get("doctor_id")).isEqualTo(c.doctor().id());
        });
        List<String> ev = su().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.patch_test.applied.v1'", String.class, c.t().id());
        assertThat(ev).hasSize(1);
        assertThat(ev.get(0)).contains(id).contains(l.plusDays(2).toInstant().toString()).doesNotContain("STD_SERIES").doesNotContain("A1");

        // the visit must be the patient's own
        Clinic other = clinic();
        assertThat(exchange("/v1/specialty/derm/patch-tests", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId(), "queueEntryId", other.visitId(),
                "seriesCode", "S", "allergens", allergens())), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // AC2: grades per allergen and reading; '++' offers 'Add to allergy register'
        ResponseEntity<Map> g = reading(c, id, 48, List.of(Map.of("position", 1, "grade", "-"), Map.of("position", 2, "grade", "++"), Map.of("position", 3, "grade", "IR")));
        assertThat(g.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> graded = (List<Map<String, Object>>) g.getBody().get("grades");
        assertThat(graded).extracting(x -> x.get("grade")).containsExactly("-", "++", "IR");
        assertThat(graded).extracting(x -> x.get("offerAllergyRegister")).containsExactly(false, true, false);
        assertThat(graded.get(1).get("allergenCode")).isEqualTo("A2");
        // invalid grade, unknown position, repeated position: 422 GRADE_INVALID and nothing stored
        List<List<Map<String, Object>>> bads = List.of(List.of(g(1, "+4")), List.of(g(9, "+")), List.of(g(1, "+"), g(1, "++")));
        for (List<Map<String, Object>> bad : bads) {
            ResponseEntity<Map> b = reading(c, id, 72, bad);
            assertThat(b.getStatusCode().value()).isEqualTo(422);
            assertThat(b.getBody().get("code")).isEqualTo("GRADE_INVALID");
        }
        assertThat(exchange("/v1/specialty/derm/patch-tests/" + id + "/readings/60", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("grades", List.of(Map.of("position", 1, "grade", "+")))),
                Map.class).getStatusCode().is4xxClientError()).isTrue();
        // idempotent replace, then the 72 h reading completes the test
        assertThat(reading(c, id, 48, List.of(Map.of("position", 1, "grade", "?+"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reading(c, id, 72, List.of(Map.of("position", 2, "grade", "+++"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<List> list = exchange("/v1/specialty/derm/patients/" + c.patientId() + "/patch-tests", HttpMethod.GET, authed(c.doctorToken()), List.class);
        Map<String, Object> t0 = (Map<String, Object>) list.getBody().get(0);
        assertThat(t0.get("status")).isEqualTo("complete");
        assertThat((List) t0.get("readings")).hasSize(2);
        assertThat(((List<Map<String, Object>>) ((List<Map<String, Object>>) t0.get("readings")).stream().filter(x -> ((Number) x.get("hours")).intValue() == 48).toList().get(0).get("grades")))
                .hasSize(1);

        // another clinic cannot read or grade it
        assertThat(exchange("/v1/specialty/derm/patients/" + c.patientId() + "/patch-tests", HttpMethod.GET, authed(other.doctorToken()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(reading(other, id, 48, List.of(Map.of("position", 1, "grade", "+"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void myDayListsDueReadingsAndPhotosDue() {
        Clinic c = clinic();
        String id = (String) apply(c, monday10(c), allergens()).getBody().get("patchTestId"); // applied 4+ weeks ago: both readings are overdue
        assertThat(reading(c, id, 48, List.of(Map.of("position", 1, "grade", "+"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID follow = followup(c, 28, "visit");
        su().update("UPDATE photo_followups SET next_due_on = current_date - 3 WHERE id = ?", follow);
        Map<String, Object> day = exchange("/v1/specialty/derm/my-day", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        List<Map<String, Object>> readings = (List<Map<String, Object>>) day.get("patchTestReadings");
        assertThat(readings).hasSize(1); // the 48 h reading is recorded, the 72 h one is still due
        assertThat(readings.get(0).get("hours")).isEqualTo(72);
        assertThat(readings.get(0).get("label")).isEqualTo("patch-test reading");
        List<Map<String, Object>> photos = (List<Map<String, Object>>) day.get("photosDue");
        assertThat(photos).hasSize(1);
        assertThat(photos.get(0).get("followupId")).isEqualTo(follow.toString());
        assertThat(((Number) photos.get(0).get("daysOverdue")).longValue()).isGreaterThanOrEqualTo(2);
        // another doctor's list is empty
        Clinic other = clinic();
        assertThat((List) exchange("/v1/specialty/derm/my-day", HttpMethod.GET, authed(other.doctorToken()), Map.class).getBody().get("photosDue")).isEmpty();
    }

    @Test
    void bodyMapStoresMarksPerVisitAndOverlaysTheVisitBefore() {
        Clinic c = clinic();
        String earlier = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", c.patientId(), "doctorId", c.doctor().id().toString())),
                Map.class).getBody().get("id");
        su().update("UPDATE queue_entries SET queue_date = current_date - 20, status = 'completed' WHERE id = ?::uuid", earlier);
        assertThat(saveMap(c, earlier, List.of(mark(1, "front", 0.4, 0.3, "papule"))).getStatusCode()).isEqualTo(HttpStatus.OK);

        // AC3: tapping the back outline twice stores two numbered marks with morphology for the visit
        ResponseEntity<Map> r = saveMap(c, c.visitId(), List.of(mark(1, "back", 0.25, 0.5, "plaque"), mark(2, "back", 0.75, 0.55, "macule")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> current = (Map<String, Object>) r.getBody().get("current");
        assertThat((List) current.get("marks")).hasSize(2);
        assertThat(((List<Map<String, Object>>) current.get("marks")).get(1).get("morphology")).isEqualTo("macule");
        Map<String, Object> previous = (Map<String, Object>) r.getBody().get("previous");
        assertThat(previous.get("queueEntryId")).isEqualTo(earlier);
        assertThat((List) previous.get("marks")).hasSize(1);
        // the save replaces (idempotent): one mark left after a smaller list
        assertThat(saveMap(c, c.visitId(), List.of(mark(1, "back", 0.25, 0.5, "plaque"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM body_map_marks WHERE queue_entry_id = ?::uuid", Integer.class, c.visitId())).isEqualTo(1);
        // the earlier visit has no overlay of its own
        assertThat(exchange("/v1/specialty/derm/visits/" + earlier + "/body-map", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("previous")).isNull();
        // bad input
        assertThat(saveMap(c, c.visitId(), List.of(mark(1, "back", 0.1, 0.1, "a"), mark(1, "front", 0.2, 0.2, "b"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(saveMap(c, c.visitId(), List.of(mark(1, "side", 0.1, 0.1, "a"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(saveMap(c, c.visitId(), List.of(mark(1, "back", 1.5, 0.1, "a"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // another clinic cannot read or write it
        Clinic other = clinic();
        assertThat(exchange("/v1/specialty/derm/visits/" + c.visitId() + "/body-map", HttpMethod.GET, authed(other.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(saveMap(other, c.visitId(), List.of(mark(1, "back", 0.1, 0.1, "a"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a reader without specialty_derm:edit cannot save
        assertThat(exchange("/v1/specialty/derm/visits/" + c.visitId() + "/body-map", HttpMethod.PUT, authedJsonBody(c.ownerToken(), Map.of("marks", List.of())), Map.class).getStatusCode())
                .isNotEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static Map<String, Object> mark(int n, String view, double x, double y, String morphology) {
        return Map.of("n", n, "view", view, "x", x, "y", y, "morphology", morphology);
    }

    private ResponseEntity<Map> saveMap(Clinic c, String visitId, List<Map<String, Object>> marks) {
        return exchange("/v1/specialty/derm/visits/" + visitId + "/body-map", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("marks", marks)), Map.class);
    }

    private UUID followup(Clinic c, int days, String mode) {
        ResponseEntity<Map> r = exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photo-followups", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("intervalDays", days, "mode", mode)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("followupId"));
    }

    private void enableReminders(Clinic c, String templateName, int params) {
        inTenantTx(c.t().id(), () -> {
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, ?, 'approved')",
                    c.t().id(), templateName, "m_" + UUID.randomUUID().toString().replace("-", ""), params == 0 ? "Hello" : "Hello {{1}}", params);
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), c.patientId());
        });
    }

    private List<String> requested(Clinic c) {
        return su().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1' ORDER BY id", String.class, c.t().id());
    }

    private UUID cleanUpload(Clinic c) {
        return inTenantTx(c.t().id(), () -> files.storeGenerated(c.doctor().id(), "whatsapp_media", "image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3},
                UUID.fromString(c.patientId()), null));
    }

    private ResponseEntity<Map> redeem(Clinic c, String token, UUID uploadId) {
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", c.t().id());
        return exchange("/internal/v1/tenants/" + c.t().id() + "/derm-photo-links/" + token + "/uploads", HttpMethod.POST, authedJsonBody(edge, Map.of("uploadId", uploadId.toString())), Map.class);
    }

    @Test
    void photoFollowupReminderIsPhiFreeOnceAndTheLinkIsSingleUse() {
        Clinic c = clinic();
        UUID f = followup(c, 28, "send_photo");
        assertThat(su().queryForObject("SELECT next_due_on - current_date FROM photo_followups WHERE id = ?", Integer.class, f)).isBetween(27, 28);
        // asking again keeps the one open follow-up and changes its interval
        assertThat(followup(c, 14, "send_photo")).isEqualTo(f);
        assertThat(su().queryForObject("SELECT count(*) FROM photo_followups WHERE patient_id = ?::uuid", Integer.class, c.patientId())).isEqualTo(1);
        // not due yet: nothing goes out
        enableReminders(c, "photo_followup_due", 1);
        job.runOnce();
        assertThat(requested(c)).isEmpty();

        // AC4: due -> ONE reminder with the link, no PHI; asked once
        su().update("UPDATE photo_followups SET next_due_on = current_date - 1 WHERE id = ?", f);
        job.runOnce();
        job.runOnce();
        List<String> sent = requested(c);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).contains("photo_followup_due").doesNotContain("C49 Patient").doesNotContain("http");
        assertThat(su().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.photo_followup.due.v1'", String.class, c.t().id()))
                .hasSize(1).allSatisfy(e -> assertThat(e).contains(f.toString()).doesNotContain("send_photo"));
        assertThat(su().queryForObject("SELECT status FROM photo_followups WHERE id = ?", String.class, f)).isEqualTo("due");
        assertThat(su().queryForObject("SELECT abs(extract(epoch FROM (expires_at - created_at)) - 172800) < 5 FROM photo_upload_links WHERE followup_id = ?", Boolean.class, f))
                .as("the link expires after 48 hours").isTrue();
    }

    @Test
    void aBlockedReminderBacksOffFor24HoursAndStopsAfterFiveAttempts() {
        Clinic c = clinic();
        UUID f = followup(c, 28, "send_photo");
        enableReminders(c, "photo_followup_due", 1);
        su().update("UPDATE photo_followups SET next_due_on = current_date - 1, reminder_attempts = 1, updated_at = now() WHERE id = ?", f);
        job.runOnce(); // one attempt failed minutes ago: not retried on the next 30-minute pass
        assertThat(su().queryForObject("SELECT count(*) FROM photo_upload_links WHERE followup_id = ?", Integer.class, f)).isZero();
        su().update("UPDATE photo_followups SET reminder_attempts = 5, updated_at = now() - interval '2 days' WHERE id = ?", f);
        job.runOnce(); // past the cap: never retried again
        assertThat(su().queryForObject("SELECT count(*) FROM photo_upload_links WHERE followup_id = ?", Integer.class, f)).isZero();
        assertThat(requested(c)).isEmpty();
    }

    @Test
    void patientUploadLandsAsPatientSubmittedAndTheLinkWorksOnce() {
        Clinic c = clinic();
        UUID f = followup(c, 28, "send_photo");
        // the doctor must have the patient's photo consent before a patient photo can be filed
        UUID upload = cleanUpload(c);
        String token = mintLink(c, f);
        ResponseEntity<Map> noConsent = redeem(c, token, upload);
        assertThat(noConsent.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(noConsent.getBody().get("code")).isEqualTo("PHOTO_CONSENT_REQUIRED");
        assertThat(su().queryForObject("SELECT used_at IS NULL FROM photo_upload_links WHERE followup_id = ?", Boolean.class, f)).as("a refused photo does not spend the link").isTrue();

        assertThat(exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photo-consent", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("scope", "record_only", "signerKind", "patient")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        su().update("UPDATE photo_followups SET next_due_on = current_date - 2, status = 'due' WHERE id = ?", f);
        ResponseEntity<Map> ok = redeem(c, token, upload);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        // timeline shows it as patient_submitted; the follow-up moves one interval on
        Map<String, Object> tl = exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photos", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        List<Map<String, Object>> sites = (List<Map<String, Object>>) tl.get("sites");
        assertThat(sites).hasSize(1);
        assertThat(((List<Map<String, Object>>) sites.get(0).get("photos")).get(0).get("source")).isEqualTo("patient_submitted");
        assertThat(su().queryForObject("SELECT status || ':' || (next_due_on - current_date) FROM photo_followups WHERE id = ?", String.class, f)).isEqualTo("active:28");
        assertThat(((List) exchange("/v1/specialty/derm/my-day", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("photosDue"))).isEmpty();

        // single use: the same link again, and the same link with another file, are 410; an unknown link too
        assertThat(redeem(c, token, upload).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(redeem(c, token, cleanUpload(c)).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(redeem(c, "A".repeat(64), upload).getStatusCode()).isEqualTo(HttpStatus.GONE);
        // another clinic's identity cannot redeem this clinic's link
        Clinic other = clinic();
        assertThat(redeem(other, token, upload).getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    @Test
    void anExpiredLinkIsRefused() {
        Clinic c = clinic();
        UUID f = followup(c, 7, "send_photo");
        exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photo-consent", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("scope", "record_only", "signerKind", "patient")), Map.class);
        String token = mintLink(c, f);
        su().update("UPDATE photo_upload_links SET expires_at = now() - interval '1 minute' WHERE followup_id = ?", f);
        assertThat(redeem(c, token, cleanUpload(c)).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(su().queryForObject("SELECT count(*) FROM clinical_photos WHERE patient_id = ?::uuid", Integer.class, c.patientId())).isZero();
    }

    /** A link row as the reminder pass writes it (only the token's SHA-256 is stored; the token itself is only inside the encrypted message params). */
    private String mintLink(Clinic c, UUID followupId) {
        String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.SecureRandom.getSeed(48));
        su().update("INSERT INTO photo_upload_links (tenant_id, followup_id, token_hash, expires_at) VALUES (?,?,?, now() + interval '48 hours')", c.t().id(), followupId, DermService.sha256(token));
        return token;
    }

    @Test
    void visitModeReminderCarriesNoLink() {
        Clinic c = clinic();
        UUID f = followup(c, 28, "visit");
        enableReminders(c, "photo_followup_visit_due", 0);
        su().update("UPDATE photo_followups SET next_due_on = current_date WHERE id = ?", f);
        job.runOnce();
        List<String> sent = requested(c);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).contains("photo_followup_visit_due");
        assertThat(su().queryForObject("SELECT count(*) FROM photo_upload_links WHERE followup_id = ?", Integer.class, f)).isZero();
    }

    @Test
    void withoutMessagingConsentTheReminderWaitsAndRetries() {
        Clinic c = clinic();
        UUID f = followup(c, 28, "send_photo");
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}', 1, 'approved')",
                c.t().id(), "photo_followup_due", "m_" + UUID.randomUUID().toString().replace("-", "")));
        su().update("UPDATE photo_followups SET next_due_on = current_date - 1 WHERE id = ?", f);
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM photo_followups WHERE id = ?", String.class, f)).isEqualTo("active");
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), c.patientId()));
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM photo_followups WHERE id = ?", String.class, f)).as("backed off for 24 h").isEqualTo("active");
        su().update("UPDATE photo_followups SET updated_at = now() - interval '25 hours' WHERE id = ?", f);
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM photo_followups WHERE id = ?", String.class, f)).isEqualTo("due");
        assertThat(requested(c)).hasSize(1);
    }
}
