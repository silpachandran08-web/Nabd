package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** W15 QA-A: OPS-006 (change_seq backfill DB functions), OPS-007 (drift gauge) and OPS-067 (async audit sealer). Cases O06-*, O07-*, O67-*. */
class W15QaAOpsApiTest extends ApiTestBase {

    @Autowired AuditService audit;
    @Autowired MeterRegistry meters;

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    // ---------------- OPS-006 ----------------

    private void relaxPatients() throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE patients ALTER COLUMN change_seq DROP NOT NULL");
            st.execute("ALTER TABLE patients DROP CONSTRAINT IF EXISTS patients_change_seq_nn");
            st.execute("ALTER TABLE prescriptions ALTER COLUMN change_seq DROP NOT NULL");
            st.execute("ALTER TABLE prescriptions DROP CONSTRAINT IF EXISTS prescriptions_change_seq_nn");
        }
    }

    private UUID oldPatient(UUID tenant, String phone) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL session_replication_role = replica");
            st.execute("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES ('" + id + "','" + tenant + "','Old','" + phone + "','1970-01-01','female')");
            c.commit();
        }
        return id;
    }

    /** A signed prescription; nullSeq=false gives it a number as if the trigger had run. */
    private UUID signedRx(SeededTenant t, SeededStaff doc, boolean nullSeq) throws Exception {
        UUID patient = oldPatient(t.id(), "+9198" + (10000000 + (int) (Math.random() * 89999999))), entry = UUID.randomUUID(), rx = UUID.randomUUID();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL session_replication_role = replica");
            st.execute("INSERT INTO queue_entries (id, encounter_id, current_stage, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, change_seq) VALUES ('" + entry + "','" + entry + "','WAITING','" + t.id()
                    + "','" + patient + "','" + doc.id() + "',(SELECT id FROM departments WHERE is_default AND tenant_id = '" + t.id() + "' LIMIT 1), current_date, " + (1 + new java.util.Random().nextInt(100000)) + ", nextval('change_seq_global'))");
            st.execute("INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, signed_by, change_seq) VALUES ('" + rx + "','" + t.id() + "','" + entry + "','" + patient + "','"
                    + doc.id() + "','signed', now() - interval '30 days', '" + doc.id() + "', " + (nullSeq ? "NULL" : "nextval('change_seq_global')") + ")");
            c.commit();
        }
        return rx;
    }

    private SeededStaff doctor(SeededTenant t) {
        return seedStaff(t, seedFullAccessRole(t.id()), "w15o-" + UUID.randomUUID() + "@a.com", "+91981" + (1000000 + (int) (Math.random() * 8_000_000)), false);
    }

    @Test
    void O06_01_batchSizeBoundsAreEnforced() throws Exception {
        SeededTenant t = seedTenant();
        for (Object bad : new Object[]{0, -1, 20001, null}) {
            assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT change_seq_backfill_batch('patients', ?)", Integer.class, bad)))
                    .as("batch %s", bad).hasMessageContaining("batch size must be 1..20000");
        }
        for (int ok : new int[]{1, 20000}) {
            assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT change_seq_backfill_batch('patients', ?)", Integer.class, ok))).isGreaterThanOrEqualTo(0);
        }
    }

    @Test
    void O06_02_onlyTheNineSyncedTablesAreAccepted_noInjection() {
        SeededTenant t = seedTenant();
        for (String name : List.of("staff", "audit_log", "patients; DROP TABLE patients", "patients\" WHERE true --", "PATIENTS", "")) {
            assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT change_seq_backfill_batch(?, 10)", Integer.class, name)))
                    .as("table '%s'", name).hasMessageContaining("not a synced table");
        }
        assertThat(su().queryForObject("SELECT count(*) FROM patients WHERE false", Integer.class)).isZero();
    }

    @Test
    void O06_03_aTenantContextOnlyNumbersItsOwnRows() throws Exception {
        SeededTenant a = seedTenant(), b = seedTenant();
        relaxPatients();
        UUID pa = oldPatient(a.id(), "+919811200001"), pb = oldPatient(b.id(), "+919811200002");
        int n = inTenantTx(a.id(), () -> jdbc.queryForObject("SELECT change_seq_backfill_batch('patients', 100)", Integer.class));
        assertThat(n).isEqualTo(1);
        assertThat(su().queryForObject("SELECT change_seq FROM patients WHERE id = ?", Long.class, pa)).isNotNull();
        assertThat(su().queryForObject("SELECT change_seq FROM patients WHERE id = ?", Long.class, pb)).as("tenant B untouched").isNull();
    }

    @Test
    void O06_04_theBackfillFlagDoesNotOutliveTheBatch_signedPrescriptionStaysFinalInTheSameTransaction() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = doctor(t);
        relaxPatients();
        UUID rx = signedRx(t, doc, true);
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
            jdbc.queryForObject("SELECT change_seq_backfill_batch('prescriptions', 10)", Integer.class);
            assertThat(jdbc.queryForObject("SELECT coalesce(current_setting('nabd.change_seq_backfill', true), '')", String.class)).isNotEqualTo("on");
            jdbc.update("UPDATE prescriptions SET signed_at = now() WHERE id = ?", rx);
        })).hasMessageContaining("signed and cannot be modified");
        assertThat(su().queryForObject("SELECT change_seq FROM prescriptions WHERE id = ?", Long.class, rx)).as("whole tx rolled back").isNull();
    }

    @Test
    void O06_05_theGuardLetsOnlyTheNumberingThrough() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = doctor(t);
        relaxPatients();
        UUID numbered = signedRx(t, doc, false), unnumbered = signedRx(t, doc, true);
        // already numbered row: even a no-op is refused in backfill mode
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
            jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
            jdbc.update("UPDATE prescriptions SET change_seq = change_seq WHERE id = ?", numbered);
        })).hasMessageContaining("signed and cannot be modified");
        // unnumbered row: any column other than change_seq is refused ...
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
            jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
            jdbc.update("UPDATE prescriptions SET signed_at = signed_at + interval '1 second' WHERE id = ?", unnumbered);
        })).hasMessageContaining("signed and cannot be modified");
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
            jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
            jdbc.update("UPDATE prescriptions SET status = 'draft' WHERE id = ?", unnumbered);
        })).isNotNull();
        // ... and the row is not numbered outside backfill mode either
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.update("UPDATE prescriptions SET change_seq = 5 WHERE id = ?", unnumbered))).hasMessageContaining("signed and cannot be modified");
        assertThat(su().queryForObject("SELECT status FROM prescriptions WHERE id = ?", String.class, unnumbered)).isEqualTo("signed");
        assertThat(su().queryForObject("SELECT change_seq FROM prescriptions WHERE id = ?", Long.class, unnumbered)).isNull();
    }

    @Test
    void O06_06_theAppRoleCannotRunTheNotNullStep() {
        SeededTenant t = seedTenant();
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT array_to_string(change_seq_finalize(), ',')", String.class)))
                .as("change_seq_finalize is for the migration owner").isNotNull();
    }

    // ---------------- OPS-007 ----------------

    @Test
    void O07_01_theDriftGaugeIsRegisteredAndNonNegative() {
        assertThat(meters.find("registry.projection.drift.rows").gauge()).isNotNull();
        assertThat(meters.find("registry.projection.drift.rows").gauge().value()).isGreaterThanOrEqualTo(0);
    }

    // ---------------- OPS-067 ----------------

    private void record(UUID t, String action, boolean async, String ip, Map<String, Object> after) {
        inTenantTx(t, () -> {
            if (async) jdbc.execute("SET LOCAL nabd.audit_async = 'on'");
            audit.record(t, "system", null, "System", "System", ip, action, "w15qa", UUID.randomUUID(), Map.of("b", 1), after);
        });
    }

    private int parked(UUID t) {
        return su().queryForObject("SELECT count(*) FROM audit_log_pending WHERE tenant_id = ?", Integer.class, t);
    }

    private int chained(UUID t, String action) {
        return su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, t, action);
    }

    @Test
    void O67_01_aRolledBackBusinessTransactionLeavesNothingParked() {
        UUID t = seedTenant().id();
        assertThatThrownBy(() -> inTenantTx(t, () -> {
            jdbc.execute("SET LOCAL nabd.audit_async = 'on'");
            audit.record(t, "system", null, "System", "System", null, "w15qa.rollback", "w15qa", UUID.randomUUID(), null, Map.of("k", "v"));
            throw new IllegalStateException("business failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(parked(t)).isZero();
        assertThat(chained(t, "w15qa.rollback")).isZero();
    }

    @Test
    void O67_02_aSealedRowKeepsItsOriginalTimeIpAndPayload() {
        UUID t = seedTenant().id();
        record(t, "w15qa.fidelity", true, "203.0.113.9", Map.of("k", "v", "n", 7));
        java.sql.Timestamp parkedAt = su().queryForObject("SELECT created_at FROM audit_log_pending WHERE tenant_id = ? AND action = 'w15qa.fidelity'", java.sql.Timestamp.class, t);
        su().queryForObject("SELECT pg_sleep(0.3) IS NULL", Boolean.class); // keep sealing visibly later than the write
        new AuditAsyncSealer(jdbc, meters).sealPending();
        Map<String, Object> row = su().queryForMap("SELECT created_at, host(ip_address) ip, after->>'k' k, (after->>'n')::int n, before->>'b' b, hash_v, row_hash FROM audit_log WHERE tenant_id = ? AND action = 'w15qa.fidelity'", t);
        assertThat(row.get("created_at")).isEqualTo(parkedAt);
        assertThat(row).containsEntry("ip", "203.0.113.9").containsEntry("k", "v").containsEntry("n", 7).containsEntry("b", "1").containsEntry("hash_v", 2);
        assertThat((String) row.get("row_hash")).isNotBlank();
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, t)).isNull();
    }

    @Test
    void O67_03_platformRowsAreChainedImmediatelyEvenWithAsyncOn() throws Exception {
        String action = "w15qa.platform." + UUID.randomUUID();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL nabd.audit_async = 'on'");
            st.execute("INSERT INTO audit_log (tenant_id, actor_type, actor_name, actor_role, action, entity_type) VALUES (NULL, 'system', 'System', 'System', '" + action + "', 'w15qa')");
            c.commit();
        }
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id IS NULL AND action = ? AND row_hash IS NOT NULL", Integer.class, action)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log_pending WHERE action = ?", Integer.class, action)).isZero();
    }

    @Test
    void O67_04_sealBatchSizeBoundsAreEnforced() {
        for (Object bad : new Object[]{0, -5, 10001, null}) {
            assertThatThrownBy(() -> su().queryForObject("SELECT audit_seal_pending(?)", Integer.class, bad)).as("batch %s", bad).hasMessageContaining("batch size must be 1..10000");
        }
    }

    @Test
    void O67_05_theAppRoleCannotReadChangeOrForgeParkedRows() {
        UUID t = seedTenant().id();
        record(t, "w15qa.tamper", true, null, Map.of("k", "v"));
        for (String sql : List.of("SELECT count(*) FROM audit_log_pending", "UPDATE audit_log_pending SET action = 'x'", "DELETE FROM audit_log_pending",
                "INSERT INTO audit_log_pending (tenant_id, actor_type, actor_name, actor_role, action, entity_type, created_at) SELECT tenant_id, actor_type, actor_name, actor_role, 'forged', entity_type, now() FROM audit_log WHERE false")) {
            assertThatThrownBy(() -> inTenantTx(t, () -> jdbc.execute(sql))).as(sql).isNotNull();
        }
        assertThat(parked(t)).isEqualTo(1);
    }

    @Test
    void O67_06_sealingKeepsArrivalOrder_andASecondPassIsHarmless() {
        UUID t = seedTenant().id();
        for (int i = 1; i <= 4; i++) record(t, "w15qa.order." + i, true, null, Map.of("i", i));
        AuditAsyncSealer sealer = new AuditAsyncSealer(jdbc, meters);
        sealer.sealPending();
        List<String> order = su().queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND action LIKE 'w15qa.order.%' ORDER BY id", String.class, t);
        assertThat(order).containsExactly("w15qa.order.1", "w15qa.order.2", "w15qa.order.3", "w15qa.order.4");
        long before = su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ?", Long.class, t);
        sealer.sealPending();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ?", Long.class, t)).isEqualTo(before);
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, t)).isNull();
    }

    @Test
    void O67_07_oneTenantsParkedRowsNeverEnterAnotherTenantsChain() {
        UUID a = seedTenant().id(), b = seedTenant().id();
        record(b, "w15qa.sync", false, null, Map.of("k", "v"));
        record(a, "w15qa.async", true, null, Map.of("k", "v"));
        record(b, "w15qa.sync2", false, null, Map.of("k", "v"));
        new AuditAsyncSealer(jdbc, meters).sealPending();
        assertThat(chained(b, "w15qa.async")).isZero();
        assertThat(chained(a, "w15qa.async")).isEqualTo(1);
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, a)).isNull();
        assertThat(su().queryForObject("SELECT verify_audit_chain(?)", Long.class, b)).isNull();
    }
}
