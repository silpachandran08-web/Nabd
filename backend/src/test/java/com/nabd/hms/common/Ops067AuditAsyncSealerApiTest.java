package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ConcurrencyHarness;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** OPS-067.2: the optional async sealer (V4982): parked rows, chained within one pass, verify intact, no fork. */
class Ops067AuditAsyncSealerApiTest extends ApiTestBase {

    @Autowired AuditService auditService;
    @Autowired MeterRegistry meters;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private void record(UUID t, String action, boolean async) {
        inTenantTx(t, () -> {
            if (async) jdbc.execute("SET LOCAL nabd.audit_async = 'on'");
            auditService.record(t, "system", null, "System", "System", null, action, "ops067", UUID.randomUUID(), null, Map.of("k", "v"));
        });
    }

    private int chained(UUID t, String action) {
        return su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, t, action);
    }

    private int parked(UUID t) {
        return su().queryForObject("SELECT count(*) FROM audit_log_pending WHERE tenant_id = ?", Integer.class, t);
    }

    @Test
    void offByDefault_rowsAreChainedInTheWritersTransaction() {
        UUID t = seedTenant().id();
        record(t, "ops067.sync", false);
        assertThat(chained(t, "ops067.sync")).isEqualTo(1);
        assertThat(parked(t)).isZero();
    }

    @Test
    void asyncOn_rowsAreParkedUnchained_thenSealedInOrder_andVerifyIsIntact() {
        UUID t = seedTenant().id();
        record(t, "ops067.before", false);
        for (int i = 0; i < 5; i++) record(t, "ops067.async", true);
        assertThat(parked(t)).isEqualTo(5);
        assertThat(chained(t, "ops067.async")).as("not in the chain until sealed").isZero();
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, t)).isNull();

        AuditAsyncSealer sealer = new AuditAsyncSealer(jdbc, meters);
        assertThat(sealer.sealPending()).isGreaterThanOrEqualTo(5); // other tenants' parked rows in a shared DB may add to it

        assertThat(parked(t)).isZero();
        assertThat(chained(t, "ops067.async")).isEqualTo(5);
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, t)).as("chain intact").isNull();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND prev_hash IS NOT NULL", Integer.class, t)).isEqualTo(5);
        assertThat(meters.find("audit.pending.rows").gauge().value()).isZero();
        assertThat(meters.find("audit.pending.oldest.seconds").gauge()).isNotNull();
    }

    @Test
    void fiftyParallelAsyncWrites_thenSealed_chainHasNoFork() {
        UUID t = seedTenant().id();
        record(t, "ops067.seed", false);
        List<Callable<Boolean>> work = new ArrayList<>();
        for (int w = 0; w < 50; w++) work.add(() -> {
            record(t, "ops067.race", true);
            return true;
        });
        ConcurrencyHarness.race(work);
        assertThat(parked(t)).isEqualTo(50);
        new AuditAsyncSealer(jdbc, meters).sealPending();
        assertThat(chained(t, "ops067.race")).isEqualTo(50);
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, t)).isNull();
        assertThat(su().queryForObject("SELECT count(DISTINCT prev_hash) = count(prev_hash) FROM audit_log WHERE tenant_id = ?", Boolean.class, t)).as("no two rows share a predecessor").isTrue();
    }

    @Test
    void parkedRowsAreNotReadableByTheAppRole_andTenantsStayApart() {
        UUID a = seedTenant().id();
        UUID b = seedTenant().id();
        record(a, "ops067.iso", true);
        assertThatThrownBy(() -> inTenantTx(b, () -> jdbc.queryForObject("SELECT count(*) FROM audit_log_pending", Integer.class))).isNotNull();
        assertThat(parked(b)).isZero();
        new AuditAsyncSealer(jdbc, meters).sealPending();
        assertThat(chained(a, "ops067.iso")).isEqualTo(1);
        assertThat(chained(b, "ops067.iso")).isZero();
    }
}
