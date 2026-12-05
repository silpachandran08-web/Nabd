package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-027: PUT /v1/clinical/prescriptions/{id}/purchase-report, the desk question, the doctor's summary field and the owner's aggregate. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln027RxPurchaseReportApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p27" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        return new Clinic(tenant, staff, loginAndGetAccessToken(staff));
    }

    private String patient(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Adherence Patient", "phone", phone(),
                "dob", java.time.LocalDate.of(1970, 1, 1).plusDays(SEQ.incrementAndGet() % 10000).toString(), "gender", "female")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String visit(Clinic c, String patient) {
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    /** Signs a one-line prescription on the visit and returns the prescription id. */
    private UUID sign(Clinic c, String qe) {
        exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "Adherence drug", "dosage", "1 tab", "frequency", "BD", "quantity", 10, "quantityUnit", "tablets")))), Map.class);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return su().queryForObject("SELECT id FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ?", UUID.class, c.t(), UUID.fromString(qe));
    }

    private void consent(Clinic c, String patient, boolean withdrawn) {
        su().update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?,'adherence_aid',CASE WHEN ? THEN now() END)",
                c.t(), UUID.fromString(patient), withdrawn);
    }

    private ResponseEntity<Map> put(String token, UUID rx, Map<String, Object> body) {
        return exchange("/v1/clinical/prescriptions/" + rx + "/purchase-report", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private static String slug(ResponseEntity<Map> r) {
        String type = String.valueOf(r.getBody().get("type"));
        return type.substring(type.lastIndexOf('/') + 1);
    }

    // AC3: no adherence consent -> the question is not shown and nothing can be recorded
    @Test
    void withoutAdherenceConsentThereIsNoQuestionAndNoRecord() {
        Clinic c = clinic();
        String p = patient(c);
        UUID rx = sign(c, visit(c, p));

        Map q = exchange("/v1/clinical/patients/" + p + "/purchase-question", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(q).containsEntry("askable", false);
        ResponseEntity<Map> r = put(c.token(), rx, Map.of("bought", "all", "source", "desk"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).isEqualTo("NO_CONSENT");
        assertThat(su().queryForObject("SELECT count(*) FROM rx_purchase_reports WHERE tenant_id = ?", Integer.class, c.t())).isZero();
    }

    // AC1 + AC2: the desk records all/some/none and where; the doctor sees it beside last medicines at the next visit
    @Test
    void theDeskRecordsTheAnswerIdempotentlyAndTheDoctorSeesItNextVisit() {
        Clinic c = clinic();
        String p = patient(c);
        UUID rx = sign(c, visit(c, p));
        consent(c, p, false);

        Map q = exchange("/v1/clinical/patients/" + p + "/purchase-question", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(q).containsEntry("askable", true).containsEntry("prescriptionId", rx.toString());
        assertThat(q.get("report")).isNull();

        ResponseEntity<Map> r = put(c.token(), rx, Map.of("bought", "some", "where", "other_pharmacy", "source", "desk"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Object at = r.getBody().get("recordedAt");
        assertThat(at).isNotNull();
        // the same answer again: same timestamp, one audit row, one event
        assertThat(put(c.token(), rx, Map.of("bought", "some", "where", "other_pharmacy", "source", "desk")).getBody().get("recordedAt")).isEqualTo(at);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'prescription.purchase_reported'", Integer.class, c.t())).isEqualTo(1);
        List<String> events = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'clinical.rx_purchase.reported.v1'", String.class, c.t());
        assertThat(events).hasSize(1).noneMatch(s -> s.contains("other_pharmacy"));

        // the next visit: the doctor's summary carries "some, other pharmacy"
        String qe2 = visit(c, p);
        Map summary = exchange("/v1/clinical/visits/" + qe2 + "/summary", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        Map last = (Map) summary.get("lastPurchase");
        assertThat(last).containsEntry("bought", "some").containsEntry("where", "other_pharmacy").containsEntry("source", "desk");

        // a correction replaces the answer (and audits it)
        assertThat(put(c.token(), rx, Map.of("bought", "all", "where", "this_clinic", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map) exchange("/v1/clinical/visits/" + qe2 + "/summary", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("lastPurchase")))
                .containsEntry("bought", "all");
        assertThat(su().queryForObject("SELECT count(*) FROM rx_purchase_reports WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(1);

        // withdrawing the consent hides it from the doctor and stops new answers
        consent(c, p, true);
        assertThat(exchange("/v1/clinical/visits/" + qe2 + "/summary", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("lastPurchase")).isNull();
        assertThat(slug(put(c.token(), rx, Map.of("bought", "none", "source", "desk")))).isEqualTo("NO_CONSENT");
    }

    @Test
    void invalidAnswersDraftsAndOtherClinicsAreRefused() {
        Clinic c = clinic();
        String p = patient(c);
        String qe = visit(c, p);
        consent(c, p, false);
        exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "Draft drug", "dosage", "1", "frequency", "OD", "quantity", 1, "quantityUnit", "tablets")))), Map.class);
        UUID draft = su().queryForObject("SELECT id FROM prescriptions WHERE tenant_id = ?", UUID.class, c.t());
        ResponseEntity<Map> d = put(c.token(), draft, Map.of("bought", "all", "source", "desk"));
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(d)).isEqualTo("NOT_SIGNED");

        exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
        assertThat(put(c.token(), draft, Map.of("bought", "maybe", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), draft, Map.of("bought", "none", "where", "online", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), draft, Map.of("bought", "all", "source", "bot")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), UUID.randomUUID(), Map.of("bought", "all", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        Clinic other = clinic();
        assertThat(put(other.token(), draft, Map.of("bought", "all", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        UUID noPerm = seedRole(c.t(), "Billing " + SEQ.incrementAndGet(), false, new ModuleGrant("billing", true, true, false, false, false, false, false));
        String t2 = loginAndGetAccessToken(seedStaff(c.tenant(), noPerm, "b27" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(put(t2, draft, Map.of("bought", "all", "source", "desk")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // AC4: the owner sees percentages only
    @Test
    void theOwnerAggregateHasPercentagesOnlyAndNoPharmacyOrPatient() {
        Clinic c = clinic();
        for (String[] a : new String[][]{{"all", "this_clinic"}, {"some", "other_pharmacy"}, {"some", "online"}, {"none", null}}) {
            String p = patient(c);
            UUID rx = sign(c, visit(c, p));
            consent(c, p, false);
            Map<String, Object> body = a[1] == null ? Map.of("bought", a[0], "source", "desk") : Map.of("bought", a[0], "where", a[1], "source", "desk");
            assertThat(put(c.token(), rx, body).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<Map> r = exchange("/v1/clinical/purchase-reports/summary", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map b = r.getBody();
        assertThat(b).containsEntry("total", 4).containsEntry("allPct", 25.0).containsEntry("somePct", 50.0).containsEntry("nonePct", 25.0);
        assertThat(b.keySet().toString()).doesNotContain("patient").doesNotContain("prescription").doesNotContain("pharmacyName");
        // another clinic counts only its own rows
        assertThat(exchange("/v1/clinical/purchase-reports/summary", HttpMethod.GET, authed(clinic().token()), Map.class).getBody()).containsEntry("total", 0);
        // the aggregate needs reports:view
        UUID desk = seedRole(c.t(), "Desk " + SEQ.incrementAndGet(), false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        String dt = loginAndGetAccessToken(seedStaff(c.tenant(), desk, "d27" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange("/v1/clinical/purchase-reports/summary", HttpMethod.GET, authed(dt), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
