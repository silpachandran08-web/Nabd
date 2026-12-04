package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.platform.entitlements.PlanEntitlements;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-044: structured specialty fields, patient attributes, schema errors, starter templates, signed-note amendment. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln044SpecialtyFieldsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 500_000);

    @Autowired
    private PlanEntitlements planEntitlements;

    private record Clinic(SeededTenant t, String ownerToken, SeededStaff doctor, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private String checkIn(String ownerToken, String patientId, SeededStaff doctor) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
    }

    /** Owner + a clinician holding the given specialty profile, one patient checked in to them. */
    private Clinic clinic(String profile) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c44.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c44.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true, professional_registration_no = 'KMC 55501' WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", profile)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C44 Patient", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, doctor, loginAndGetAccessToken(doctor), patientId, checkIn(ownerToken, patientId, doctor));
    }

    private ResponseEntity<Map> putObs(Clinic c, String fieldSetId, int version, Map<String, Object> values, String reason) {
        Map<String, Object> body = new HashMap<>(Map.of("version", version, "values", values));
        if (reason != null) body.put("amendmentReason", reason);
        return exchange("/v1/specialty/visits/" + c.visitId() + "/observations/" + fieldSetId, HttpMethod.PUT, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private ResponseEntity<Map> putAttr(Clinic c, String key, int version, Object value) {
        return exchange("/v1/specialty/patients/" + c.patientId() + "/attributes/" + key, HttpMethod.PUT,
                authedJsonBody(c.doctorToken(), Map.of("version", version, "value", value)), Map.class);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    @Test
    void ac_a_dermVisitFieldsAreValidatedAndStoredPerVisit() {
        Clinic c = clinic("DERM");
        ResponseEntity<Map> sets = exchange("/v1/specialty/field-sets/derm", HttpMethod.GET, authed(c.doctorToken()), Map.class);
        assertThat(sets.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sets.getBody().toString()).contains("derm_visit", "lesion_morphology", "distribution");

        ResponseEntity<Map> saved = putObs(c, "derm_visit", 1, Map.of("lesion_morphology", "papule", "distribution", "face"), null);
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).containsEntry("saved", true);

        Map<String, Object> list = exchange("/v1/specialty/visits/" + c.visitId() + "/observations", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat(list.toString()).contains("derm_visit", "papule", "face");
        assertThat(list).containsEntry("noteSigned", false);

        // another visit of the same patient has its own (empty) observations
        String second = checkIn(c.ownerToken(), c.patientId(), c.doctor());
        Map<String, Object> other = exchange("/v1/specialty/visits/" + second + "/observations", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat((List) other.get("items")).isEmpty();

        // replay of identical values: no second event
        assertThat(putObs(c, "derm_visit", 1, Map.of("lesion_morphology", "papule", "distribution", "face"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.observation.recorded.v1'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM specialty_observations")).isEqualTo(1);
    }

    @Test
    void ac_b_patientAttributeShowsOnLaterVisits_andChangesAreVersioned() {
        Clinic c = clinic("DERM");
        assertThat(putAttr(c, "fitzpatrick", 1, "IV").getStatusCode()).isEqualTo(HttpStatus.OK);
        String later = checkIn(c.ownerToken(), c.patientId(), c.doctor());
        assertThat(later).isNotEqualTo(c.visitId());
        Map<String, Object> attrs = exchange("/v1/specialty/patients/" + c.patientId() + "/attributes", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat(attrs.toString()).contains("fitzpatrick", "IV");

        assertThat(putAttr(c, "fitzpatrick", 1, "IV").getStatusCode()).isEqualTo(HttpStatus.OK); // replay: no-op
        assertThat(count(c, "SELECT count(*) FROM specialty_patient_attribute_events")).isEqualTo(1);
        assertThat(putAttr(c, "fitzpatrick", 1, "V").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(c, "SELECT count(*) FROM specialty_patient_attribute_events")).isEqualTo(2);
        assertThat(exchange("/v1/specialty/patients/" + c.patientId() + "/attributes", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().toString())
                .contains("value=V");
        assertThat(putAttr(c, "fitzpatrick", 1, "VII").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void ac_c_invalidValueIs422WithTheSchemaPath() {
        Clinic c = clinic("ORTH");
        ResponseEntity<Map> bad = putObs(c, "orth_visit", 1, Map.of("injury_side", "middle"), null);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(bad.getBody()).containsEntry("code", "SCHEMA_VALIDATION");
        assertThat(bad.getBody().toString()).contains("/values/injury_side");
        assertThat(putObs(c, "orth_visit", 1, Map.of("injury_side", "left"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(putObs(c, "orth_visit", 1, Map.of("injury_side", "left", "extra", "x"), null).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> stale = putObs(c, "orth_visit", 99, Map.of("injury_side", "right"), null);
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.getBody()).containsEntry("code", "SCHEMA_VERSION_STALE");
    }

    @Test
    void ac_d_newTenantHasStarterTemplatesForGpAndPed() {
        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        String slug = "c44-" + SEQ.incrementAndGet();
        String jobId = (String) exchange("/v1/platform/provisioning-jobs", HttpMethod.POST, authedJsonBody(op, Map.of(
                "tenantSlug", slug, "tenantName", "Clinic " + slug, "region", "IN", "ownerEmail", "owner-" + slug + "@nabd.health",
                "ownerName", "Test Owner", "ownerMobile", "+9198765" + String.format("%05d", SEQ.incrementAndGet() % 100000),
                "brandName", "Brand " + slug, "path", "self_serve")), Map.class).getBody().get("id");
        Map<String, Object> body = null;
        for (int i = 0; i < 6; i++) {
            body = exchange("/v1/platform/provisioning-jobs/" + jobId + "/advance", HttpMethod.POST, authed(op), Map.class).getBody();
        }
        assertThat(body.get("status")).isEqualTo("done");
        UUID tenantId = UUID.fromString((String) body.get("createdTenantId"));
        List<String> codes = inTenantTx(tenantId, () -> jdbc.queryForList(
                "SELECT specialty_code FROM note_templates WHERE tenant_id = ? AND scope = 'clinic' AND doctor_id IS NULL AND tags @> '[\"starter\"]'::jsonb",
                String.class, tenantId));
        assertThat(codes).contains("GP", "PED").doesNotHaveDuplicates();
    }

    @Test
    void ac_e_editingASignedVisitNeedsTheAmendmentFlow() {
        Clinic c = clinic("DERM");
        assertThat(putObs(c, "derm_visit", 1, Map.of("lesion_morphology", "papule"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/notes/" + c.visitId(), HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("subjective", "itch")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/notes/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> blocked = putObs(c, "derm_visit", 1, Map.of("lesion_morphology", "plaque"), null);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(blocked.getBody()).containsEntry("code", "NOTE_SIGNED");
        assertThat(putObs(c, "derm_visit", 1, Map.of("lesion_morphology", "plaque"), "Corrected morphology").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'specialty_observation.amended'")).isEqualTo(1);
    }

    @Test
    void permissionPlanLapseAndTenantIsolation() {
        Clinic c = clinic("DERM");
        UUID deskRole = seedRole(c.t().id(), "Desk", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        String desk = loginAndGetAccessToken(seedStaff(c.t(), deskRole, "r" + SEQ.incrementAndGet() + "@c44.test", phone(), false));
        assertThat(exchange("/v1/specialty/visits/" + c.visitId() + "/observations/derm_visit", HttpMethod.PUT,
                authedJsonBody(desk, Map.of("version", 1, "values", Map.of("distribution", "x"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // another tenant cannot reach this visit
        Clinic other = clinic("DERM");
        assertThat(exchange("/v1/specialty/visits/" + c.visitId() + "/observations/derm_visit", HttpMethod.PUT,
                authedJsonBody(other.doctorToken(), Map.of("version", 1, "values", Map.of("distribution", "x"))), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(count(other, "SELECT count(*) FROM specialty_observations")).isZero();

        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        ResponseEntity<Map> plan = exchange("/v1/platform/plans", HttpMethod.POST, authedJsonBody(op, Map.of(
                "code", "c44-" + UUID.randomUUID(), "name", "P", "monthlyPriceCents", 100000, "currency", "INR",
                "active", true, "modules", List.of("billing", "specialty_gp"), "limits", Map.of("seats", 20, "branches", 2))), Map.class);
        assertThat(exchange("/v1/platform/billing/subscriptions/" + c.t().id(), HttpMethod.POST, authedJsonBody(op, Map.of("planId",
                plan.getBody().get("id"), "mrrCents", 100000, "renewalDate", LocalDate.now().plusDays(30).toString())), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        planEntitlements.evict(c.t().id());
        ResponseEntity<Map> refused = putObs(c, "derm_visit", 1, Map.of("distribution", "arms"), null);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.getBody()).containsEntry("code", "ENTITLEMENT_EXPIRED");
    }
}
