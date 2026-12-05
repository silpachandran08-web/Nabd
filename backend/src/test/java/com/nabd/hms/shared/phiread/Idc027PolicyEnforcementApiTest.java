package com.nabd.hms.shared.phiread;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.exchange.api.ClinicalReadPolicy;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-027: the PEP's decision is logged (AC3), the bundle version is published (AC4), the note floor holds (AC6), tenants stay apart, overhead is small (AC5). */
class Idc027PolicyEnforcementApiTest extends ApiTestBase {

    // signing a note needs a registered clinician; every staff member seeded here is one (same as ClinicalReadScopeApiTest)
    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    @Autowired ClinicalReadScope scopes;
    @Autowired ClinicalReadPolicy pdp;
    @Autowired PhiReadRecorder recorder;
    @Autowired List<InfoContributor> infoContributors;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private String patient(String token, String name, String phone) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone, "dob", "1990-01-01", "gender", "female")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).isTrue();
        return (String) r.getBody().get("id");
    }

    private String checkIn(String token, String patientId, UUID doctorId) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctorId.toString())), Map.class).getBody().get("id");
    }

    private ResponseEntity<Map> get(String token, String path, String requestId) {
        HttpHeaders h = new HttpHeaders();
        h.putAll(authed(token).getHeaders());
        if (requestId != null) h.set("X-Request-Id", requestId);
        return exchange(path, HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    @Test
    void permitIsLoggedWithBundleVersionDecisionAndDeterminingPolicy() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "p27a@a.com", "+919820000001", false);
        String token = loginAndGetAccessToken(doc);
        String p = patient(token, "Policy Pat", "+919990027001");
        String rid = UUID.randomUUID().toString();

        assertThat(get(token, "/v1/clinical/patients/" + p + "/timeline", rid).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recorder.awaitIdle(10_000)).isTrue();

        Map<String, Object> row = su.queryForMap("SELECT policy_version, decision, policy_ids FROM phi_read_log WHERE request_id = ?", rid);
        assertThat(row.get("policy_version")).isEqualTo(pdp.bundleVersion());
        assertThat(row.get("decision")).isEqualTo("permit");
        assertThat(java.util.Arrays.asList((String[]) ((java.sql.Array) row.get("policy_ids")).getArray())).contains("permit-clinical-read");
    }

    @Test
    void deniedReadIsLoggedWithDenyDecisionAndDeterminingFloorPolicy() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "p27x@a.com", "+919820000011", false);
        UUID recRole = seedRole(t.id(), "Reception", false, fullGrant("clinical"), fullGrant("patients"), fullGrant("queue"));
        su.update("UPDATE roles SET preset_code = 'receptionist' WHERE id = ?", recRole);
        SeededStaff rec = seedStaff(t, recRole, "p27xr@a.com", "+919820000012", false);
        String docToken = loginAndGetAccessToken(doc);
        String recToken = loginAndGetAccessToken(rec);
        String p = patient(docToken, "Deny Pat", "+919990027011");
        String q = checkIn(docToken, p, doc.id());
        exchange("/v1/clinical/notes/" + q, HttpMethod.PATCH, authedJsonBody(docToken, Map.of("subjective", "Fever")), Map.class);
        String rid = UUID.randomUUID().toString();

        assertThat(get(recToken, "/v1/clinical/notes/" + q, rid).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(recorder.awaitIdle(10_000)).isTrue();

        Map<String, Object> row = su.queryForMap("SELECT decision, policy_version, policy_ids, actor_id, patient_id::text AS pid FROM phi_read_log WHERE request_id = ?", rid);
        assertThat(row.get("decision")).isEqualTo("deny");
        assertThat(row.get("policy_version")).isEqualTo(pdp.bundleVersion());
        assertThat(java.util.Arrays.asList((String[]) ((java.sql.Array) row.get("policy_ids")).getArray())).contains("floor-role-no-clinical-notes");
        assertThat(row.get("actor_id")).isEqualTo(rec.id());
        assertThat(row.get("pid")).isEqualTo(p);
    }

    @Test
    void anotherTenantsPatientDenialLeavesNoRow() throws Exception {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        SeededStaff docA = seedStaff(a, seedFullAccessRole(a.id()), "p27na@a.com", "+919820000013", false);
        SeededStaff docB = seedStaff(b, seedFullAccessRole(b.id()), "p27nb@b.com", "+919820000014", false);
        String p = patient(loginAndGetAccessToken(docA), "Other Tenant Pat", "+919990027012");
        String rid = UUID.randomUUID().toString();

        assertThat(get(loginAndGetAccessToken(docB), "/v1/clinical/patients/" + p + "/timeline", rid).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(recorder.awaitIdle(10_000)).isTrue();

        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE request_id = ?", Integer.class, rid)).isZero();
    }

    @Test
    void deployedBundleVersionIsPublishedInActuatorInfo() {
        Info.Builder b = new Info.Builder();
        infoContributors.forEach(c -> c.contribute(b));
        @SuppressWarnings("unchecked")
        Map<String, Object> bundle = (Map<String, Object>) b.build().getDetails().get("policyBundle");
        assertThat(bundle.get("version")).isEqualTo(pdp.bundleVersion());
        assertThat(String.valueOf(bundle.get("version"))).matches("\\d+\\+[0-9a-f]{12}");
    }

    @Test
    void receptionPresetIsAlwaysDeniedClinicalNotesEvenWithClinicalGrants() {
        SeededTenant t = seedTenant();
        UUID fullRole = seedFullAccessRole(t.id());
        SeededStaff doc = seedStaff(t, fullRole, "p27d@a.com", "+919820000002", false);
        UUID recRole = seedRole(t.id(), "Reception", false, fullGrant("clinical"), fullGrant("patients"), fullGrant("queue")); // the Owner role name is taken by fullRole
        su.update("UPDATE roles SET preset_code = 'receptionist' WHERE id = ?", recRole);
        SeededStaff rec = seedStaff(t, recRole, "p27r@a.com", "+919820000003", false);
        String docToken = loginAndGetAccessToken(doc);
        String recToken = loginAndGetAccessToken(rec);
        String p = patient(docToken, "Floor Pat", "+919990027002");
        String q = checkIn(docToken, p, doc.id());

        exchange("/v1/clinical/notes/" + q, HttpMethod.PATCH, authedJsonBody(docToken, Map.of("subjective", "Fever")), Map.class);
        ResponseEntity<Map> dr = get(docToken, "/v1/clinical/notes/" + q, null);
        assertThat(dr.getStatusCode()).as(String.valueOf(dr.getBody()) + " q=" + q).isEqualTo(HttpStatus.OK);
        for (String path : List.of("/v1/clinical/notes/" + q, "/v1/clinical/notes/" + q + "/amendments")) {
            ResponseEntity<Map> r = get(recToken, path, null);
            assertThat(r.getStatusCode()).as(path).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(String.valueOf(r.getBody().get("type"))).as(path).endsWith("/read-denied");
        }
    }

    @Test
    void anotherTenantsStaffGetsPatientNotFoundForPatientAndVisit() {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        SeededStaff docA = seedStaff(a, seedFullAccessRole(a.id()), "p27ta@a.com", "+919820000004", false);
        SeededStaff docB = seedStaff(b, seedFullAccessRole(b.id()), "p27tb@b.com", "+919820000005", false);
        String tokenA = loginAndGetAccessToken(docA);
        String tokenB = loginAndGetAccessToken(docB);
        String p = patient(tokenA, "Tenant A Pat", "+919990027003");
        String q = checkIn(tokenA, p, docA.id());

        for (String path : List.of("/v1/clinical/patients/" + p + "/timeline", "/v1/clinical/notes/" + q, "/v1/clinical/visits/" + q + "/documents")) {
            ResponseEntity<Map> r = get(tokenB, path, null);
            assertThat(r.getStatusCode()).as(path).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(String.valueOf(r.getBody().get("type"))).as(path).endsWith("/patient-not-found");
        }
        assertThat(get(tokenA, "/v1/clinical/patients/" + p + "/timeline", null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void pepOverheadPerReadStaysUnder20msAtP95() {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "p27p@a.com", "+919820000006", false);
        String token = loginAndGetAccessToken(doc);
        UUID p = UUID.fromString(patient(token, "Timing Pat", "+919990027004"));
        ReadScope scope = new ReadScope(t.id(), doc.id(), null, List.of(), "doctor", "all_patients", false);

        for (int i = 0; i < 30; i++) scopes.requirePatient(scope, p); // warm the pool, plan cache and JNI
        List<Long> nanos = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            long s = System.nanoTime();
            scopes.requirePatient(scope, p);
            nanos.add(System.nanoTime() - s);
        }
        Collections.sort(nanos);
        long p95ms = nanos.get((int) Math.ceil(200 * 0.95) - 1) / 1_000_000;
        assertThat(p95ms).as("PEP p95 over 200 reads (ms)").isLessThan(20);
    }
}
