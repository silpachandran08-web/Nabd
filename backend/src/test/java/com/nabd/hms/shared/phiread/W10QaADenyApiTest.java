package com.nabd.hms.shared.phiread;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-A, IDC-027 (D1-D4). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaADenyApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 200_000) + 500_000);

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    @Autowired PhiReadRecorder recorder;
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Doc(SeededTenant t, UUID role, SeededStaff doc, String token, String patientId) {
    }

    private String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Doc doc() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff d = seedStaff(t, role, "wqc" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(d);
        String p = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Wq Cond " + SEQ.incrementAndGet(), "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        return new Doc(t, role, d, token, p);
    }

    private ResponseEntity<Map> addCondition(Doc d, Map<String, Object> body) {
        return exchange("/v1/clinical/patients/" + d.patientId() + "/conditions", HttpMethod.POST, authedJsonBody(d.token(), body), Map.class);
    }

    private List<String> stored(UUID tenantId, String table, String id) {
        String joined = inTenantTx(tenantId, () -> jdbc.queryForObject("SELECT array_to_string(sensitivity, ',') FROM " + table + " WHERE id = ?::uuid", String.class, id));
        return joined.isEmpty() ? List.of() : List.of(joined.split(","));
    }

    private record Deny(SeededTenant t, SeededStaff doc, SeededStaff rec, String docToken, String recToken, String patientId, String queueId) {
    }

    private Deny deny() {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "wqd" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        UUID recRole = seedRole(t.id(), "Reception", false, fullGrant("clinical"), fullGrant("patients"), fullGrant("queue"));
        su.update("UPDATE roles SET preset_code = 'receptionist' WHERE id = ?", recRole);
        SeededStaff rec = seedStaff(t, recRole, "wqr" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        String dt = loginAndGetAccessToken(doc);
        String p = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(dt, Map.of("name", "Deny Name Zed", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String q = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(dt, Map.of("patientId", p, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        exchange("/v1/clinical/notes/" + q, HttpMethod.PATCH, authedJsonBody(dt, Map.of("subjective", "Secretfever")), Map.class);
        return new Deny(t, doc, rec, dt, loginAndGetAccessToken(rec), p, q);
    }

    private ResponseEntity<Map> get(String token, String path, String rid) {
        HttpHeaders h = new HttpHeaders();
        h.putAll(authed(token).getHeaders());
        h.set("X-Request-Id", rid);
        return exchange(path, HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    @Test
    void d1d2d3_deniedReadsAreLoggedOnePerReadWithoutPhi_nonexistentPatientHasNoRow() throws Exception {
        Deny d = deny();
        List<String> rids = List.of(UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
        for (String rid : rids) assertThat(get(d.recToken(), "/v1/clinical/notes/" + d.queueId(), rid).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(recorder.awaitIdle(10_000)).isTrue();
        for (String rid : rids) {
            assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE request_id = ? AND decision = 'deny'", Integer.class, rid)).isEqualTo(1);
        }
        // no PHI anywhere in the deny row
        String row = su.queryForObject("SELECT row_to_json(l)::text FROM phi_read_log l WHERE request_id = ?", String.class, rids.get(0));
        assertThat(row).doesNotContain("Secretfever").doesNotContain("Deny Name Zed");
        assertThat(su.queryForObject("SELECT tenant_id FROM phi_read_log WHERE request_id = ?", UUID.class, rids.get(0))).isEqualTo(d.t().id());

        // D3: a patient id that does not exist
        String rid = UUID.randomUUID().toString();
        ResponseEntity<Map> r = get(d.recToken(), "/v1/clinical/patients/" + UUID.randomUUID() + "/timeline", rid);
        assertThat(r.getStatusCode().is5xxServerError()).isFalse();
        assertThat(recorder.awaitIdle(10_000)).isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE request_id = ?", Integer.class, rid)).isZero();
    }

    @Test
    void d4_aCallerWithoutClinicalViewIsRejectedBeforeThePolicyAndLeavesNoRow() throws Exception {
        Deny d = deny();
        UUID role = seedRole(d.t().id(), "NoClin", false, fullGrant("queue"));
        String tok = loginAndGetAccessToken(seedStaff(d.t(), role, "wqn" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        String rid = UUID.randomUUID().toString();
        assertThat(get(tok, "/v1/clinical/notes/" + d.queueId(), rid).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(recorder.awaitIdle(10_000)).isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE request_id = ?", Integer.class, rid)).isZero();
    }
}
