package com.nabd.hms.qa;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave 2 QA-A: gaps in PLT-059 read-only isolation, PHL-049 public verify errors, CLN-033 activation audit. */
class AutoW2QaAApiTest extends ApiTestBase {

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String owner(SeededTenant t) {
        UUID role = seedFullAccessRole(t.id());
        return loginAndGetAccessToken(seedStaff(t, role, "o-" + t.slug() + "@qa.test", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readOnly(String token) {
        return (List<Map<String, Object>>) exchange("/v1/me/entitlements", HttpMethod.GET, authed(token), Map.class).getBody().get("readOnlyModules");
    }

    /** C2 + C4: another clinic never sees or changes a clinic's read-only rows; anonymous gets 401. */
    @Test
    void readOnlyModulesAreIsolatedPerClinic() {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        String ownerA = owner(a);
        String ownerB = owner(b);
        su().update("INSERT INTO master.tenant_module_readonly (tenant_id, module_code, export_until) VALUES (?, 'packages', now() + interval '90 days')", a.id());
        // a clinic with no subscription is unrestricted, so the module counts as on and the row is not listed (expected)
        assertThat(readOnly(ownerB)).isEmpty();
        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM master.tenant_module_readonly", Integer.class))).isZero();
        assertThat(inTenantTx(b.id(), () -> jdbc.update("DELETE FROM master.tenant_module_readonly"))).isZero();
        assertThat(inTenantTx(b.id(), () -> jdbc.update("UPDATE master.tenant_module_readonly SET export_until = now()"))).isZero();
        assertThatThrownBy(() -> inTenantTx(b.id(), () -> jdbc.update(
                "INSERT INTO master.tenant_module_readonly (tenant_id, module_code, export_until) VALUES (?, 'lab', now())", a.id())))
                .rootCause().hasMessageContaining("row-level security");
        assertThat(su().queryForObject("SELECT count(*) FROM master.tenant_module_readonly WHERE tenant_id = ?", Integer.class, a.id())).isEqualTo(1);
        assertThat(exchange("/v1/me/entitlements", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /** A2b: unknown and malformed verify codes give the same 404 body, never 500, and are not cacheable. */
    @Test
    void publicVerifyErrorsAreIdenticalAndNotCached() {
        ResponseEntity<String> unknown = exchange("/v1/public/lab/verify/" + "a".repeat(32), HttpMethod.GET, HttpEntity.EMPTY, String.class);
        ResponseEntity<String> malformed = exchange("/v1/public/lab/verify/zz-not-hex", HttpMethod.GET, HttpEntity.EMPTY, String.class);
        ResponseEntity<String> longCode = exchange("/v1/public/lab/verify/" + "a".repeat(5000), HttpMethod.GET, HttpEntity.EMPTY, String.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformed.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(longCode.getStatusCode().is5xxServerError()).isFalse();
        assertThat(malformed.getBody().replaceAll("\"(instance|traceId)\":\"[^\"]*\"", "")).isEqualTo(unknown.getBody().replaceAll("\"(instance|traceId)\":\"[^\"]*\"", ""));
        assertThat(String.valueOf(unknown.getHeaders().getCacheControl())).as("404 Cache-Control").contains("no-store");
    }

    /** B1b: a CSO activation writes a platform audit row; a refused one (below floor) writes none. */
    @Test
    void alertTierActivationIsAudited() {
        String op = platformLoginAndGetAccessToken(seedOperator("qaa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        List<Map<String, Object>> rows = su().queryForList("SELECT kind, severity, tier FROM alert_tiers WHERE region = 'IN' AND version = 1");
        assertThat(rows).hasSize(14);
        int before = su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id IS NULL AND action = 'alert_tiers.version_activated'", Integer.class);
        ResponseEntity<Map> ok = exchange("/internal/v1/clinical/alert-tiers/IN/versions", HttpMethod.POST,
                authedJsonBody(op, Map.of("tiers", rows, "csoAckRef", "CSO-QA-1", "reason", "qa activation")), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id IS NULL AND action = 'alert_tiers.version_activated'", Integer.class)).isEqualTo(before + 1);
        ResponseEntity<Map> noAck = exchange("/internal/v1/clinical/alert-tiers/IN/versions", HttpMethod.POST, authedJsonBody(op, Map.of("tiers", rows, "reason", "qa activation")), Map.class);
        assertThat(noAck.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id IS NULL AND action = 'alert_tiers.version_activated'", Integer.class)).isEqualTo(before + 1);
    }
}
