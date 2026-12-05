package com.nabd.hms.clinical;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import com.nabd.hms.common.ModuleGrant;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-A, IDC-028 (C1-C5). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaAConditionsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 200_000) + 500_000);

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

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

    @Test
    void c1c2_icdCodeBoundariesAndFloors() {
        Doc d = doc();
        for (String bad : List.of("B2", "B20.", "B20.12345", "HIV", "20B", "B 20", "B20;DROP", "BB20", " B20", "B20 ")) {
            ResponseEntity<Map> r = addCondition(d, Map.of("condition", "x", "icd10Code", bad));
            assertThat(r.getStatusCode().is4xxClientError()).as("[%s] -> %s %s", bad, r.getStatusCode(), r.getBody()).isTrue();
        }
        ResponseEntity<Map> blank = addCondition(d, Map.of("condition", "Asthma", "icd10Code", ""));
        assertThat(blank.getStatusCode().is5xxServerError()).as("blank code %s", blank.getBody()).isFalse();
        ResponseEntity<Map> none = addCondition(d, Map.of("condition", "Asthma"));
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(none.getBody().get("icd10Code")).isNull();
        for (String ok : List.of("J45", "J45.9", "E11.65", "a00")) {
            assertThat(addCondition(d, Map.of("condition", "ok " + ok, "icd10Code", ok)).getStatusCode()).as(ok).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<Map> f = addCondition(d, Map.of("condition", "Low mood", "icd10Code", "F32.1"));
        assertThat(f.getBody().get("icd10Code")).isEqualTo("F32.1");
        assertThat(stored(d.t().id(), "chronic_conditions", (String) f.getBody().get("id"))).containsExactly("mental_health");
        // GET echoes the structured code
        List<Map> list = exchange("/v1/clinical/patients/" + d.patientId() + "/conditions", HttpMethod.GET, authed(d.token()), List.class).getBody();
        assertThat(list).anySatisfy(m -> assertThat(m.get("icd10Code")).isEqualTo("F32.1"));
        // Z21 is HIV, Z30 is not
        assertThat(stored(d.t().id(), "chronic_conditions", (String) addCondition(d, Map.of("condition", "z", "icd10Code", "Z21")).getBody().get("id"))).containsExactly("hiv_sti");
    }

    @Test
    void c3c4c5_allergyUnmarkPermissionTenantReplay() {
        Doc a = doc();
        Doc b = doc();
        String id = (String) exchange("/v1/clinical/patients/" + a.patientId() + "/allergies", HttpMethod.POST, authedJsonBody(a.token(), Map.of("substance", "Latex", "severity", "mild")), Map.class).getBody().get("id");
        UUID viewRole = seedRole(a.t().id(), "WqClinView", false, new ModuleGrant("clinical", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(a.t(), viewRole, "wqv" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        Map<String, Object> body = Map.of("categories", List.of("reproductive"), "reason", "Patient asked");
        assertThat(exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(viewer, body), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(b.token(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(stored(a.t().id(), "patient_allergies", id)).isEmpty();

        assertThat(exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(a.token(), body), Map.class).getBody().get("sensitivity")).isEqualTo(List.of("reproductive"));
        exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(a.token(), body), Map.class); // replay
        Map<String, Object> clear = Map.of("categories", List.of(), "reason", "Marked in error");
        assertThat(exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(a.token(), clear), Map.class).getBody().get("sensitivity")).isEqualTo(List.of());
        exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(a.token(), clear), Map.class); // replay of the unmark
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical_record.sensitivity_marked' AND entity_id = ?::uuid", Integer.class, a.t().id(), id)).isEqualTo(2);
        // missing reason, unknown category: 400
        assertThat(exchange("/v1/clinical/allergies/" + id + "/sensitivity", HttpMethod.POST, authedJsonBody(a.token(), Map.of("categories", List.of("genetic"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // the allergy list carries the (now empty) labels field
        List<Map> list = exchange("/v1/clinical/patients/" + a.patientId() + "/allergies", HttpMethod.GET, authed(a.token()), List.class).getBody();
        assertThat(list.get(0)).containsKey("sensitivity");
    }

}
