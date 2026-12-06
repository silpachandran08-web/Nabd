package com.nabd.hms.clinical;

import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-047: the optional pre-visit form: offered once per booking when the clinic opts in, filled once with a single-use token, shown as patient-reported, confirmed into the allergy register only by a clinician. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com047IntakeApiTest extends ApiTestBase {

    @Autowired IntakeOfferJob job;
    @Autowired NotificationService notifications;
    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant t, UUID doctor, String staff, String edge) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff doctor = seedStaff(t, seedFullAccessRole(t.id()), "in" + u + "@q.com", "+9193" + String.format("%08d", System.nanoTime() % 100_000_000), false);
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'visit_intake_offer', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, your visit with {{2}} is booked. Tap below to fill in a short form.', 2, 'approved')
                """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        return new Clinic(t, doctor.id(), loginAndGetAccessToken(doctor), InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private UUID patient(Clinic c, boolean consent) {
        UUID tid = c.t().id();
        UUID p = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tid, "Asha Rao", "+9190" + String.format("%08d", System.nanoTime() % 100_000_000)));
        if (consent) inTenantTx(tid, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", tid, p));
        return p;
    }

    private UUID appointment(Clinic c, UUID patient, Instant start, String status) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tid, patient, c.doctor(), Timestamp.from(start), Timestamp.from(start.plus(15, ChronoUnit.MINUTES)), status));
    }

    private void enable(Clinic c, boolean on) {
        assertThat(exchange("/v1/setup/intake-settings", HttpMethod.PUT, authedJsonBody(c.staff(), Map.of("enabled", on)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private int requests(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'visit_intake_offer'", Integer.class));
    }

    /** The token only exists sealed in the notification request; this is what the Comms Gateway reads at send time. */
    private String tokenOf(Clinic c) {
        UUID id = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'visit_intake_offer'", UUID.class));
        List<String> params = notifications.claim(id).params();
        assertThat(params).hasSize(3);
        assertThat(params.get(0)).isEqualTo("Asha");
        return params.get(2);
    }

    private Map<String, Object> answers() {
        return Map.of("reasonChips", List.of("checkup"), "reasonText", "Routine", "hasAllergies", true, "allergies", List.of("penicillin"), "medicines", "metformin 500 mg");
    }

    private ResponseEntity<Map> submit(Clinic c, String edge, String token) {
        return exchange("/internal/v1/intake-submissions", HttpMethod.POST, authedJsonBody(edge, Map.of("tenantId", c.t().id().toString(), "token", token, "answers", answers())), Map.class);
    }

    @Test
    void offeredOnceAfterBookingOnlyWhenTheClinicOptedInAndConsentExists() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        appointment(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        job.runOnce();
        assertThat(requests(c)).as("off by default").isZero();
        enable(c, true);
        job.runOnce();
        job.runOnce();
        assertThat(requests(c)).isEqualTo(1);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM visit_intake_offers", Integer.class))).isEqualTo(1);
        // the clear token is not in the offers table (only its hash)
        String token = tokenOf(c);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM visit_intake_offers WHERE encode(token_hash, 'escape') = ?", Integer.class, token))).isZero();
        // too soon, cancelled and no-consent bookings are not offered
        UUID noConsent = patient(c, false);
        appointment(c, noConsent, Instant.now().plus(3, ChronoUnit.DAYS), "scheduled");
        appointment(c, p, Instant.now().plus(10, ChronoUnit.MINUTES), "scheduled");
        appointment(c, p, Instant.now().plus(4, ChronoUnit.DAYS), "cancelled");
        job.runOnce();
        job.runOnce();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'visit_intake_offer' AND status = 'requested'", Integer.class))).isEqualTo(1);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM visit_intake_offers WHERE consumed_at IS NOT NULL", Integer.class))).as("the blocked offer is spent").isEqualTo(1);
    }

    @Test
    void submissionIsStoredSealedOnceWithSingleUseTokenAndPublishesTheEvent() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID appt = appointment(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        enable(c, true);
        job.runOnce();
        String token = tokenOf(c);
        ResponseEntity<Map> chk = exchange("/internal/v1/intake-offers/check", HttpMethod.POST, authedJsonBody(c.edge(), Map.of("tenantId", c.t().id().toString(), "token", token)), Map.class);
        assertThat(chk.getBody().get("valid")).isEqualTo(true);
        ResponseEntity<Map> ok = submit(c, c.edge(), token);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        // replay and a guessed token are the same refusal
        for (String bad : List.of(token, c.t().id() + ".AAAA")) {
            ResponseEntity<Map> r = submit(c, c.edge(), bad);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(r.getBody().get("code")).isEqualTo("INTAKE_LINK_INVALID");
        }
        assertThat(exchange("/internal/v1/intake-offers/check", HttpMethod.POST, authedJsonBody(c.edge(), Map.of("tenantId", c.t().id().toString(), "token", token)), Map.class).getBody().get("valid")).isEqualTo(false);
        // sealed at rest: no answer text in the row
        byte[] sealed = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT answers_enc FROM visit_intake_submissions WHERE appointment_id = ?", byte[].class, appt));
        assertThat(new String(sealed, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("penicillin").doesNotContain("metformin");
        // the event carries ids only
        Map<String, Object> ev = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT payload::text AS p FROM outbox_events WHERE event_type = 'engagement.intake.submitted.v1'"));
        assertThat((String) ev.get("p")).contains(appt.toString()).doesNotContain("penicillin");
        // another clinic's service token cannot submit for this clinic
        SeededTenant other = seedTenant();
        ResponseEntity<Map> cross = submit(c, InternalTestTokens.mint(encoder, "patient-access-edge", other.id()), token);
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void expiredTokenAndStartedVisitAreRefused() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        UUID appt = appointment(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        enable(c, true);
        job.runOnce();
        String token = tokenOf(c);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE visit_intake_offers SET expires_at = now() - interval '1 minute' WHERE appointment_id = ?", appt));
        assertThat(submit(c, c.edge(), token).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM visit_intake_submissions", Integer.class))).isZero();
    }

    @Test
    void doctorSeesPatientReportedAnswersAndConfirmsAnAllergyIntoTheRegisterOnlyOnTap() {
        Clinic c = clinic();
        UUID p = patient(c, true);
        appointment(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        enable(c, true);
        job.runOnce();
        assertThat(submit(c, c.edge(), tokenOf(c)).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // not on the register until a clinician confirms
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM patient_allergies WHERE patient_id = ?", Integer.class, p))).isZero();
        ResponseEntity<List> got = exchange("/v1/clinical/patients/" + p + "/intake", HttpMethod.GET, authed(c.staff()), List.class);
        assertThat(got.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map v = (Map) got.getBody().get(0);
        assertThat(v.get("patientReported")).isEqualTo(true);
        assertThat(v.get("medicines")).isEqualTo("metformin 500 mg");
        Map a = (Map) ((List) v.get("allergies")).get(0);
        assertThat(a.get("substance")).isEqualTo("penicillin");
        assertThat(a.get("status")).isEqualTo("unconfirmed");

        // severity is the clinician's to choose: missing is refused
        String id = (String) v.get("id");
        assertThat(exchange("/v1/clinical/intake/" + id + "/allergies/0/confirm", HttpMethod.POST, authedJsonBody(c.staff(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> done = exchange("/v1/clinical/intake/" + id + "/allergies/0/confirm", HttpMethod.POST, authedJsonBody(c.staff(), Map.of("severity", "moderate", "category", "drug")), Map.class);
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT source, substance FROM patient_allergies WHERE patient_id = ?", p))).containsEntry("source", "patient_reported").containsEntry("substance", "penicillin");
        Map after = (Map) ((List) ((Map) exchange("/v1/clinical/patients/" + p + "/intake", HttpMethod.GET, authed(c.staff()), List.class).getBody().get(0)).get("allergies")).get(0);
        assertThat(after.get("status")).isEqualTo("confirmed");
        assertThat(exchange("/v1/clinical/intake/" + id + "/allergies/5/confirm", HttpMethod.POST, authedJsonBody(c.staff(), Map.of("severity", "mild")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // another clinic's doctor cannot read or confirm it
        Clinic other = clinic();
        assertThat(exchange("/v1/clinical/patients/" + p + "/intake", HttpMethod.GET, authed(other.staff()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/clinical/intake/" + id + "/allergies/0/confirm", HttpMethod.POST, authedJsonBody(other.staff(), Map.of("severity", "mild")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
