package com.nabd.hms.clinical;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-012: ICD-10 search ranking with favourites, coded diagnoses on a visit, UNKNOWN_CODE, NOTE_SIGNED and tenant isolation. */
class Cln012DiagnosisApiTest extends ApiTestBase {

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Visit(String token, String queueEntryId, UUID tenantId) {
    }

    private Visit visit(String email, String phone, String patientPhone) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doc = seedStaff(tenant, roleId, email, phone, false);
        String token = loginAndGetAccessToken(doc);
        exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7,
                "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Dx Patient", "phone", patientPhone, "dob", "1990-01-01", "gender", "male")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        return new Visit(token, qe, tenant.id());
    }

    private ResponseEntity<Map> search(String token, String q) {
        return exchange("/v1/clinical/icd10/search?q=" + q.replace(" ", "+") + "&limit=10", HttpMethod.GET, authed(token), Map.class);
    }

    private static List<String> codes(ResponseEntity<Map> r) {
        return ((List<Map<String, Object>>) r.getBody().get("items")).stream().map(i -> (String) i.get("code")).toList();
    }

    private ResponseEntity<Map> put(Visit v, Object items) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(v.token());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/v1/clinical/visits/" + v.queueEntryId() + "/diagnoses", HttpMethod.PUT,
                new HttpEntity<>(objectMapper.writeValueAsString(Map.of("items", items)), h), Map.class);
    }

    @Test
    void searchRanksFavouritesThenExactCodeThenPrefixAndLabelsTheList() {
        Visit v = visit("cln012a@a.com", "+919600120001", "+919999120001");

        ResponseEntity<Map> diab = search(v.token(), "type 2 diab");
        assertThat(diab.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(codes(diab)).containsExactlyInAnyOrder("E11", "E11.2", "E11.9");
        assertThat(diab.getBody().get("source")).isEqualTo("WHO");
        assertThat(diab.getBody().get("version")).isNotNull();

        assertThat(codes(search(v.token(), "e11")).get(0)).isEqualTo("E11"); // exact code first
        assertThat(search(v.token(), "e").getBody().get("items")).isEqualTo(List.of()); // under 2 characters

        exchange("/v1/clinical/icd10/favourites/E11.2", HttpMethod.PUT, authed(v.token()), Void.class);
        ResponseEntity<Map> starred = search(v.token(), "type 2 diab");
        assertThat(codes(starred).get(0)).isEqualTo("E11.2");
        assertThat(((List<Map<String, Object>>) starred.getBody().get("items")).get(0).get("favourite")).isEqualTo(true);
        assertThat(exchange("/v1/clinical/icd10/favourites/I99", HttpMethod.PUT, authed(v.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void twoDiagnosesWriteTwoRowsAndTheDraftNotesSummary() {
        Visit v = visit("cln012b@a.com", "+919600120002", "+919999120002");
        exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.PATCH, authedJsonBody(v.token(), Map.of("subjective", "Thirst")), Map.class);

        ResponseEntity<Map> r = put(v, List.of(Map.of("code", "I10", "primary", false), Map.of("code", "e11.9", "primary", true, "qualifier", "newly found")));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        String summary = "Type 2 diabetes mellitus without complications (E11.9); Essential (primary) hypertension (I10)";
        assertThat(r.getBody().get("summary")).isEqualTo(summary);
        assertThat(count(v.tenantId(), "SELECT count(*) FROM visit_diagnoses WHERE tenant_id = ?")).isEqualTo(2);
        Map note = exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.GET, authed(v.token()), Map.class).getBody();
        assertThat(note.get("diagnosis")).isEqualTo(summary);
        // an autosave carrying stale free text does not overwrite the generated summary
        Map after = exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.PATCH,
                authedJsonBody(v.token(), Map.of("diagnosis", "stale text")), Map.class).getBody();
        assertThat(after.get("diagnosis")).isEqualTo(summary);
        assertThat(count(v.tenantId(), "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'visit_diagnoses.recorded'")).isEqualTo(1);

        // replace, not append
        put(v, List.of(Map.of("code", "I10", "primary", true)));
        assertThat(count(v.tenantId(), "SELECT count(*) FROM visit_diagnoses WHERE tenant_id = ?")).isEqualTo(1);
    }

    @Test
    void unknownCodeIs422AndNeedsExactlyOnePrimary() {
        Visit v = visit("cln012c@a.com", "+919600120003", "+919999120003");

        ResponseEntity<Map> unknown = put(v, List.of(Map.of("code", "Z99.9", "primary", true)));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(unknown.getBody().get("type")).asString().contains("UNKNOWN_CODE");
        assertThat(put(v, List.of(Map.of("code", "I10", "primary", false))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(v, List.of(Map.of("code", "I10", "primary", true), Map.of("code", "E11.9", "primary", true))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count(v.tenantId(), "SELECT count(*) FROM visit_diagnoses WHERE tenant_id = ?")).isZero();
    }

    @Test
    void aSignedNoteRefusesNewDiagnoses() {
        Visit v = visit("cln012d@a.com", "+919600120004", "+919999120004");
        exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.PATCH, authedJsonBody(v.token(), Map.of("assessment", "x")), Map.class);
        exchange("/v1/clinical/notes/" + v.queueEntryId() + "/sign", HttpMethod.POST, authed(v.token()), Map.class);

        ResponseEntity<Map> r = put(v, List.of(Map.of("code", "I10", "primary", true)));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("type")).asString().contains("NOTE_SIGNED");
    }

    @Test
    void anotherClinicCannotWriteOrSeeAVisitsDiagnoses() {
        Visit a = visit("cln012e@a.com", "+919600120005", "+919999120005");
        Visit b = visit("cln012f@a.com", "+919600120006", "+919999120006");
        put(a, List.of(Map.of("code", "I10", "primary", true)));

        // B sends A's queue entry id: 404, nothing written
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(b.token());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> r = exchange("/v1/clinical/visits/" + a.queueEntryId() + "/diagnoses", HttpMethod.PUT,
                new HttpEntity<>("{\"items\":[{\"code\":\"E11.9\",\"primary\":true}]}", h), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count(b.tenantId(), "SELECT count(*) FROM visit_diagnoses WHERE tenant_id = ?")).isZero();
        // RLS: with B's tenant bound, A's row is invisible even without a tenant filter
        Integer visible = inTenantTx(b.tenantId(), () -> jdbc.queryForObject("SELECT count(*) FROM visit_diagnoses", Integer.class));
        assertThat(visible).isZero();
    }

    private int count(UUID tenantId, String sql) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject(sql, Integer.class, tenantId));
    }
}
