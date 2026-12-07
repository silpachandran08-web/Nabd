package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-038: deleted TRAILING audit rows are caught (the chain walk alone cannot see them); platform chain verify + status. */
class Plt038AuditChainTruncationApiTest extends ApiTestBase {

    private static final String KEY = "test-only-" + UUID.randomUUID();

    @Autowired AuditService auditService;
    @Autowired TenantScope tenantScope;
    @Autowired MeterRegistry meters;
    @Autowired EventPublisher eventPublisher;

    private AuditChainSealer sealer() {
        return new AuditChainSealer(jdbc, tenantScope, meters, KEY, java.time.Clock.systemUTC(), eventPublisher);
    }

    private void record(UUID t) {
        inTenantTx(t, () -> auditService.record(t, "system", null, "System", "System", null, "plt038.write", "plt038", UUID.randomUUID(), null, Map.of("k", "v")));
    }

    private static void replicaExec(String sql) throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute(sql);
        }
    }

    @Test
    void deletingTheTrailingTenantRow_isCaught_whileTheWalkAloneStaysBlind() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        record(t);
        record(t);
        AuditChainSealer s = sealer();
        s.verifyAll(); // checkpoints the head
        long last = new JdbcTemplate(superuserDataSource()).queryForObject("SELECT max(id) FROM audit_log WHERE tenant_id = ?", Long.class, t);
        replicaExec("DELETE FROM audit_log WHERE id = " + last);

        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain(?)", Long.class, t))).as("the bare walk cannot see a missing tail").isNull();
        double before = meters.counter("audit.chain.truncations").count();
        assertThat(s.verifyAll()).isGreaterThanOrEqualTo(1);
        assertThat(meters.counter("audit.chain.truncations").count() - before).isGreaterThanOrEqualTo(1);
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? "
                + "AND event_type = 'shared.audit_chain.verify_failed.v1'", Integer.class, t)).isEqualTo(1);
    }

    @Test
    void deletingAllRowsAfterTheCheckpoint_isAlsoCaught_andAnIntactChainStaysQuiet() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        AuditChainSealer s = sealer();
        s.verifyAll();
        s.verifyAll();
        assertThat(tenantScope.run(t, () -> jdbc.queryForObject("SELECT count(*) FROM audit_chain_checkpoints", Integer.class))).isEqualTo(1);
        replicaExec("DELETE FROM audit_log WHERE tenant_id = '" + t + "'");
        assertThat(s.verifyAll()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void platformChain_isVerifiedNightly_deletedTailIsCaught_andStatusReportsIt() throws Exception {
        SeededOperator op = seedOperator("plt038-" + UUID.randomUUID() + "@nabd.health", "compliance_dpo", false);
        String token = platformLoginAndGetAccessToken(op);
        auditService.recordPlatform("system", null, "System", "System", null, "plt038.platform", "plt038", UUID.randomUUID(), null, Map.of("k", "1"));
        auditService.recordPlatform("system", null, "System", "System", null, "plt038.platform", "plt038", UUID.randomUUID(), null, Map.of("k", "2"));
        AuditChainSealer s = sealer();
        s.verifyAll();
        ResponseEntity<Map> ok = exchange("/v1/platform/audit-chain/status", HttpMethod.GET, authed(token), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("intact")).isEqualTo(true);
        assertThat(ok.getBody().get("tipId")).isNotNull();

        var su = new JdbcTemplate(superuserDataSource());
        long tip = su.queryForObject("SELECT max(id) FROM audit_log WHERE tenant_id IS NULL", Long.class);
        String saved = su.queryForObject("SELECT row_to_json(a)::text FROM audit_log a WHERE id = ?", String.class, tip);
        replicaExec("DELETE FROM audit_log WHERE id = " + tip);
        try {
            ResponseEntity<Map> bad = exchange("/v1/platform/audit-chain/status", HttpMethod.GET, authed(token), Map.class);
            assertThat(bad.getBody().get("intact")).isEqualTo(false);
            assertThat(bad.getBody().get("truncated")).isEqualTo(true);
            double before = meters.counter("audit.chain.platform.verify.failures").count();
            assertThat(s.verifyAll()).isGreaterThanOrEqualTo(1);
            assertThat(meters.counter("audit.chain.platform.verify.failures").count() - before).isEqualTo(1.0);
        } finally { // the platform chain is shared by every test: put the row back
            replicaExec("INSERT INTO audit_log OVERRIDING SYSTEM VALUE SELECT (json_populate_record(null::audit_log, '" + saved.replace("'", "''") + "'::json)).*");
        }
        assertThat(exchange("/v1/platform/audit-chain/status", HttpMethod.GET, authed(token), Map.class).getBody().get("intact")).isEqualTo(true);
    }

    @Test
    void statusIsForbiddenWithoutAuditComplianceView() {
        SeededOperator billing = seedOperator("plt038-b-" + UUID.randomUUID() + "@nabd.health", "billing", false);
        ResponseEntity<Map> resp = exchange("/v1/platform/audit-chain/status", HttpMethod.GET, authed(platformLoginAndGetAccessToken(billing)), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
