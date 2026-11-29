package com.nabd.hms.platform.provisioning;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Disabled;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-062 QA (independent): auth on the /internal commands, key reuse, failed-then-retried commands, audit rows, no raw 500s, live-clinic compensation. */
class Plt062QaCellProvisioningTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private String cp() {
        return InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("tenants:provision")));
    }

    private ResponseEntity<Map> post(String token, UUID key, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) h.set("Idempotency-Key", key.toString());
        return exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private Map<String, Object> createBody(UUID id, String slug) {
        return new HashMap<>(Map.of("tenantId", id.toString(), "slug", slug, "name", "Qa Clinic " + slug, "region", "IN",
                "timezone", "Asia/Kolkata", "ownerContact", Map.of("name", "Owner Qa", "email", slug + "@qa.test", "mobile", "+919800000002")));
    }

    private int tenants(UUID id) {
        return su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, id);
    }

    private int logRows(UUID key) {
        return su.queryForObject("SELECT count(*) FROM master.provisioning_command_log WHERE idempotency_key = ?", Integer.class, key);
    }

    private UUID created(String prefix) {
        UUID id = UUID.randomUUID();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", createBody(id, prefix + id.toString().substring(0, 8))).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        return id;
    }

    @Test
    void noTokenAStaffTokenAndAServiceTokenWithoutTheScopeAreRefusedOnEveryCommand() {
        SeededTenant clinic = seedTenant();
        SeededStaff staff = seedStaff(clinic, seedFullAccessRole(clinic.id()), "qa062-" + UUID.randomUUID() + "@a.com", "+919300062101", false);
        String staffToken = loginAndGetAccessToken(staff);
        String noScope = InternalTestTokens.mint(encoder, "patient-access-edge", clinic.id());
        // a token whose own tenants claim lists the clinic must still not lifecycle it without the scope
        String base = "/internal/v1/tenants/" + clinic.id();
        UUID newId = UUID.randomUUID();
        Map<String, Object> create = createBody(newId, "au-" + newId.toString().substring(0, 8));
        Map<String, Object> life = Map.of("to", "suspended", "reason", "x", "approvedBy", List.of("a", "b"));
        for (String token : new String[] {null, staffToken, noScope}) {
            String who = token == null ? "none" : token == staffToken ? "staff" : "noscope";
            assertThat(post(token, UUID.randomUUID(), "/internal/v1/tenants", create).getStatusCode().value()).as("create " + who).isIn(401, 403);
            assertThat(post(token, UUID.randomUUID(), base + "/provisioning-steps/go_live", null).getStatusCode().value()).as("step " + who).isIn(401, 403);
            assertThat(post(token, UUID.randomUUID(), base + "/compensations/create_tenant", null).getStatusCode().value()).as("comp " + who).isIn(401, 403);
            assertThat(post(token, UUID.randomUUID(), base + "/lifecycle", life).getStatusCode().value()).as("life " + who).isIn(401, 403);
        }
        assertThat(tenants(newId)).isZero();
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, clinic.id())).isEqualTo("active");
        assertThat(su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, clinic.id())).isEqualTo(1);
    }

    @Test
    void aKeyReusedForAnotherClinicOrAnotherStepIsRefusedAndNothingIsCreated() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), key = UUID.randomUUID();
        assertThat(post(cp(), key, "/internal/v1/tenants", createBody(a, "ka-" + a.toString().substring(0, 8))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // same key, another clinic
        assertThat(post(cp(), key, "/internal/v1/tenants", createBody(b, "kb-" + b.toString().substring(0, 8))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(b)).isZero();
        // same key, a step on the first clinic
        assertThat(post(cp(), key, "/internal/v1/tenants/" + a + "/provisioning-steps/seed_presets", null).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // same key, a compensation of the first clinic: must not run (and must not delete it)
        assertThat(post(cp(), key, "/internal/v1/tenants/" + a + "/compensations/create_tenant", null).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(a)).isEqualTo(1);
    }

    @Test
    void aCommandThatFailedLeavesNoRowSoTheSameKeyCanBeRetriedAfterTheCauseIsFixed() {
        // create refused (unknown plan): no tenant, no log row; the same key then succeeds with a good body
        UUID id = UUID.randomUUID(), key = UUID.randomUUID();
        String slug = "rt-" + id.toString().substring(0, 8);
        Map<String, Object> bad = createBody(id, slug);
        bad.put("planCode", "NO_SUCH_PLAN");
        assertThat(post(cp(), key, "/internal/v1/tenants", bad).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(id)).isZero();
        assertThat(logRows(key)).isZero();
        assertThat(post(cp(), key, "/internal/v1/tenants", createBody(id, slug)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(logRows(key)).isEqualTo(1);

        // a step that failed (copy_config on a plain clinic) leaves no row either
        UUID stepKey = UUID.randomUUID();
        String base = "/internal/v1/tenants/" + id;
        assertThat(post(cp(), stepKey, base + "/provisioning-steps/copy_config", null).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(logRows(stepKey)).isZero();
    }

    @Test
    void twoParallelCallsWithTheSameKeyMakeOneClinicAndBothAnswer201() throws Exception {
        UUID id = UUID.randomUUID(), key = UUID.randomUUID();
        Map<String, Object> body = createBody(id, "par-" + id.toString().substring(0, 8));
        String token = cp();
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<ResponseEntity<Map>> call = () -> post(token, key, "/internal/v1/tenants", body);
            Future<ResponseEntity<Map>> f1 = pool.submit(call), f2 = pool.submit(call);
            assertThat(f1.get().getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(f2.get().getStatusCode()).isEqualTo(HttpStatus.CREATED);
        } finally {
            pool.shutdownNow();
        }
        assertThat(tenants(id)).isEqualTo(1);
        assertThat(logRows(key)).isEqualTo(1);
    }

    @Test
    void compensatingAClinicThatWasNotCreatedByTheSagaRemovesNothing() {
        SeededTenant existing = seedTenant();
        String base = "/internal/v1/tenants/" + existing.id();
        for (String step : List.of("create_tenant", "seed_presets", "invite_owner")) {
            ResponseEntity<Map> r = post(cp(), UUID.randomUUID(), base + "/compensations/" + step, null);
            assertThat(r.getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody().get("status")).as(step).isEqualTo("nothing_to_undo");
        }
        assertThat(tenants(existing.id())).isEqualTo(1);
        // and none of the steps may act on a clinic it did not create
        assertThat(post(cp(), UUID.randomUUID(), base + "/provisioning-steps/seed_presets", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void auditRowsExistForCreateCompensationAndLifecycleAndNoOwnerContactIsInThem() {
        UUID id = created("aud-");
        String base = "/internal/v1/tenants/" + id;
        assertThat(post(cp(), UUID.randomUUID(), base + "/compensations/create_tenant", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_tenant.cell_created' AND entity_id = ?", Integer.class, id))
                .isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_tenant.cell_compensated' AND entity_id = ?", Integer.class, id))
                .isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action LIKE 'platform_tenant.cell_%' AND entity_id = ? AND (after::text LIKE '%@qa.test%' OR after::text LIKE '%+91%')",
                Integer.class, id)).isZero();

        SeededTenant clinic = seedTenant();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/" + clinic.id() + "/lifecycle",
                Map.of("to", "suspended", "reason", "qa", "approvedBy", List.of("op-a", "op-b"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_tenant.lifecycle_approved' AND tenant_id = ?", Integer.class, clinic.id()))
                .isEqualTo(1);
    }

    @Test
    void garbageInputsGiveClientErrorsNeverARaw500() {
        UUID id = created("g-");
        String base = "/internal/v1/tenants/" + id;
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/not-a-uuid/provisioning-steps/go_live", null).getStatusCode().is5xxServerError()).as("bad tenant id").isFalse();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/not-a-uuid/compensations/go_live", null).getStatusCode().is5xxServerError()).as("bad tenant id comp").isFalse();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/not-a-uuid/lifecycle", Map.of("to", "suspended", "reason", "x")).getStatusCode().is5xxServerError()).isFalse();
        assertThat(post(cp(), UUID.randomUUID(), base + "/compensations/bogus", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // lifecycle: unknown tenant, unknown target state, no body fields
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/" + UUID.randomUUID() + "/lifecycle",
                Map.of("to", "active", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        SeededTenant clinic = seedTenant();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/" + clinic.id() + "/lifecycle",
                Map.of("to", "banana", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants/" + clinic.id() + "/lifecycle", Map.of("to", "active")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // create: bad owner mobile, bad timezone, unknown region code, region/phone mismatch, branch from an unknown source
        for (Map.Entry<String, Object> bad : Map.<String, Object>of("timezone", "Mars/Olympus", "region", "XX").entrySet()) {
            UUID x = UUID.randomUUID();
            Map<String, Object> b = createBody(x, "bd-" + x.toString().substring(0, 8));
            b.put(bad.getKey(), bad.getValue());
            assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", b).getStatusCode().is4xxClientError()).as(bad.getKey()).isTrue();
            assertThat(tenants(x)).isZero();
        }
        for (String mobile : List.of("abc", "12", "+12")) {
            UUID x = UUID.randomUUID();
            Map<String, Object> b = createBody(x, "mb-" + x.toString().substring(0, 8));
            b.put("ownerContact", Map.of("name", "O", "email", "mb" + x.toString().substring(0, 6) + "@qa.test", "mobile", mobile));
            assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", b).getStatusCode().is4xxClientError()).as("mobile " + mobile).isTrue();
            assertThat(tenants(x)).isZero();
        }
        UUID br = UUID.randomUUID();
        Map<String, Object> orphan = createBody(br, "orph-" + br.toString().substring(0, 8));
        orphan.put("branch", Map.of("sourceTenantId", UUID.randomUUID().toString(), "code", "B9"));
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", orphan).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(br)).isZero();
    }

    @Test
    void aBranchCannotBeCreatedUnderAnotherOwnersBrand() {
        UUID src = created("own-");
        UUID br = UUID.randomUUID();
        Map<String, Object> b = createBody(br, "xo-" + br.toString().substring(0, 8)); // another owner's email
        b.put("branch", Map.of("sourceTenantId", src.toString(), "code", "X1"));
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", b).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(br)).isZero();
    }

    /**
     * QA defect D1 (production, PLT-062): compensate answers 409 TENANT_LIVE only for go_live and create_tenant. A compensation of
     * invite_owner / seed_presets on a clinic that already went live is executed: deleteStaff(tenant) removes EVERY staff row of the
     * live clinic (and deleteSeededRoles its roles). This happens when the Control Plane's go_live response is lost three times: it
     * fails the job and compensates invite_owner and seed_presets first, on a clinic that is live. Remove @Disabled once the cell refuses.
     */
    @Disabled("QA defect D1: compensation of invite_owner/seed_presets is not refused on a live clinic (production fix needed)")
    @Test
    void compensatingInviteOwnerOrSeedPresetsOfALiveClinicIsRefusedAndItsStaffSurvive() {
        UUID id = created("live-");
        String base = "/internal/v1/tenants/" + id;
        for (String step : List.of("seed_presets", "invite_owner", "go_live")) {
            assertThat(post(cp(), UUID.randomUUID(), base + "/provisioning-steps/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
        }
        int staff = su.queryForObject("SELECT count(*) FROM staff WHERE tenant_id = ?", Integer.class, id);
        int roles = su.queryForObject("SELECT count(*) FROM roles WHERE tenant_id = ?", Integer.class, id);
        assertThat(staff).isPositive();
        for (String step : List.of("invite_owner", "seed_presets")) {
            assertThat(post(cp(), UUID.randomUUID(), base + "/compensations/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.CONFLICT);
        }
        assertThat(su.queryForObject("SELECT count(*) FROM staff WHERE tenant_id = ?", Integer.class, id)).isEqualTo(staff);
        assertThat(su.queryForObject("SELECT count(*) FROM roles WHERE tenant_id = ?", Integer.class, id)).isEqualTo(roles);
    }
}
