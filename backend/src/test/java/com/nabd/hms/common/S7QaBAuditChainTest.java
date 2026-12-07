package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ConcurrencyHarness;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave 7 QA-B: PLT-038 incremental audit verify, checkpoints and the verify_failed event beyond Ops067's one test. */
class S7QaBAuditChainTest extends ApiTestBase {

    private static final String KEY = "qa-b-only-" + UUID.randomUUID();

    @Autowired AuditService auditService;
    @Autowired TenantScope tenantScope;
    @Autowired MeterRegistry meters;
    @Autowired EventPublisher eventPublisher;

    private AuditChainSealer sealer(String key) {
        return new AuditChainSealer(jdbc, tenantScope, meters, key, java.time.Clock.systemUTC(), eventPublisher);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private void record(UUID t) {
        inTenantTx(t, () -> auditService.record(t, "system", null, "System", "System", null, "qab.write", "qab", UUID.randomUUID(), null, Map.of("k", "v")));
    }

    private List<Long> ids(UUID t) {
        return su().queryForList("SELECT id FROM audit_log WHERE tenant_id = ? ORDER BY id", Long.class, t);
    }

    private long cps(UUID t) {
        return su().queryForObject("SELECT count(*) FROM audit_chain_checkpoints WHERE tenant_id = ?", Long.class, t);
    }

    private List<String> failEvents(UUID t) {
        return su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'shared.audit_chain.verify_failed.v1' ORDER BY id", String.class, t);
    }

    private void tamper(long id) throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("UPDATE audit_log SET after = '{\"k\":\"changed\"}' WHERE id = " + id);
        }
    }

    private void delete(long id) throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("DELETE FROM audit_log WHERE id = " + id);
        }
    }

    private Map<String, Object> head(UUID t) {
        return su().queryForMap("SELECT id, row_hash FROM audit_log WHERE tenant_id = ? ORDER BY id DESC LIMIT 1", t);
    }

    @Test
    void ac01_ac02_withoutASealKeyNoCheckpointIsWrittenAndTamperIsStillCaughtByFullWalk() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        record(t);
        AuditChainSealer s = sealer("");
        s.verifyAll();
        s.verifyAll();
        assertThat(cps(t)).isZero();
        tamper(ids(t).get(0));
        s.verifyAll();
        assertThat(failEvents(t)).hasSize(1);
        assertThat(objectMapper.readValue(failEvents(t).get(0), Map.class).get("incremental")).isEqualTo(false);
    }

    @Test
    void ac03_ac11_ac12_checkpointOnlyWhenHeadMovesRacingSealersAreSafeAndPayloadIsIdsOnly() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        AuditChainSealer s = sealer(KEY);
        List<Callable<Object>> work = List.of(s::verifyAll, s::verifyAll, s::verifyAll);
        ConcurrencyHarness.race(work);
        assertThat(cps(t)).isEqualTo(1);
        s.verifyAll();
        assertThat(cps(t)).isEqualTo(1);
        record(t);
        s.verifyAll();
        assertThat(cps(t)).isEqualTo(2);

        tamper(ids(t).get(1));
        s.verifyAll();
        Map<String, Object> p = objectMapper.readValue(failEvents(t).get(0), Map.class);
        assertThat(p.keySet()).containsExactlyInAnyOrder("version", "tenantId", "firstBadId", "incremental");
    }

    @Test
    void ac04_aRowBeforeTheNewestCheckpointIsNotReWalkedNightlyButTheFullVerifyFindsIt() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        record(t);
        record(t);
        AuditChainSealer s = sealer(KEY);
        s.verifyAll();
        long first = ids(t).get(0);
        tamper(first);
        s.verifyAll();
        int events = failEvents(t).size();
        Long full = inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain(?)", Long.class, t));
        System.out.println("QAB AC-04 incrementalEvents=" + events + " fullVerifyBadId=" + full + " tamperedId=" + first);
        assertThat(full).isEqualTo(first);
        assertThat(events).as("documented limitation: incremental run does not see rows before the checkpoint").isZero();
    }

    @Test
    void ac05_ac06_ac07_tamperAtOrAfterTheCheckpointIsFlaggedNeverCheckpointedAndRefiresNightly() throws Exception {
        UUID t = seedTenant().id();
        record(t);
        record(t);
        AuditChainSealer s = sealer(KEY);
        s.verifyAll();
        long cpId = ids(t).get(1);
        tamper(cpId); // the checkpointed row itself
        s.verifyAll();
        assertThat(failEvents(t)).hasSize(1);
        Map<String, Object> ev = objectMapper.readValue(failEvents(t).get(0), Map.class);
        assertThat(ev.get("incremental")).isEqualTo(true);
        assertThat(((Number) ev.get("firstBadId")).longValue()).isEqualTo(cpId);

        UUID u = seedTenant().id();
        record(u);
        s.verifyAll();
        su().update("UPDATE audit_chain_checkpoints SET signature = 'deadbeef' WHERE tenant_id = ?", u);
        s.verifyAll();
        assertThat(failEvents(u)).as("forged checkpoint signature").hasSize(1);

        UUID v = seedTenant().id();
        record(v);
        s.verifyAll();
        record(v);
        tamper(ids(v).get(1));
        long before = cps(v);
        s.verifyAll();
        s.verifyAll();
        assertThat(cps(v)).as("a failure is never checkpointed").isEqualTo(before);
        assertThat(failEvents(v)).as("re-fires every night until fixed").hasSize(2);
    }

    @Test
    void ac08_aTamperedTenantDoesNotBlockOrFalselyFlagAnother() throws Exception {
        UUID a = seedTenant().id();
        UUID b = seedTenant().id();
        record(a);
        record(b);
        record(b);
        AuditChainSealer s = sealer(KEY);
        s.verifyAll();
        record(a);
        record(b);
        tamper(ids(b).get(2));
        s.verifyAll();
        assertThat(failEvents(a)).isEmpty();
        assertThat(failEvents(b)).hasSize(1);
        assertThat(cps(a)).isEqualTo(2);
        assertThat(cps(b)).isEqualTo(1);
    }

    @Test
    void ac09_checkpointsAreTenantIsolatedAndAppendOnlyForTheAppRole() {
        UUID a = seedTenant().id();
        UUID b = seedTenant().id();
        record(a);
        record(b);
        sealer(KEY).verifyAll();
        assertThat(inTenantTx(a, () -> jdbc.queryForList("SELECT tenant_id FROM audit_chain_checkpoints", UUID.class))).containsOnly(a);
        assertThatThrownBy(() -> inTenantTx(a, () -> jdbc.update("INSERT INTO audit_chain_checkpoints (tenant_id, last_id, last_hash, signature) VALUES (?, 999999999, 'h', 's')", b)))
                .as("insert for another tenant").isNotNull();
        assertThatThrownBy(() -> inTenantTx(a, () -> jdbc.update("UPDATE audit_chain_checkpoints SET signature = 'x'"))).as("update denied").isNotNull();
        assertThatThrownBy(() -> inTenantTx(a, () -> jdbc.update("DELETE FROM audit_chain_checkpoints"))).as("delete denied").isNotNull();
        assertThat(cps(b)).isEqualTo(1);
        // no tenant bound: nothing visible
        assertThat(jdbc.queryForList("SELECT tenant_id FROM audit_chain_checkpoints", UUID.class)).isEmpty();
    }

    @Test
    void ac10_ac13_verifyFromEdgeCasesAndCrossTenantProbe() throws Exception {
        UUID t = seedTenant().id();
        UUID other = seedTenant().id();
        for (int i = 0; i < 4; i++) record(t);
        record(other);
        List<Long> ids = ids(t);
        String h2 = su().queryForObject("SELECT row_hash FROM audit_log WHERE id = ?", String.class, ids.get(1));
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(1), h2))).isNull();
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(1), "wrong"))).isEqualTo(ids.get(1));
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(3) + 1000, "x"))).isNull();

        // a probe for another tenant's chain from inside a tenant session: does the definer function ignore RLS?
        Long probe = inTenantTx(other, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(1), "wrong"));
        System.out.println("QAB AC-13 cross-tenant verify_audit_chain_from from tenant session returned " + probe + " (row id of a chain the caller does not own)");

        delete(ids.get(2)); // a mid-chain row removed after the checkpoint
        Long afterDelete = inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(1), h2));
        System.out.println("QAB AC-10 mid-chain delete -> " + afterDelete + " (expect next row " + ids.get(3) + ")");
        assertThat(afterDelete).isEqualTo(ids.get(3));
        delete(ids.get(1)); // the checkpointed row itself
        Long cpDeleted = inTenantTx(t, () -> jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, t, ids.get(1), h2));
        System.out.println("QAB AC-10 checkpointed-row delete -> " + cpDeleted);
        assertThat(cpDeleted).isNotNull();
    }
}
