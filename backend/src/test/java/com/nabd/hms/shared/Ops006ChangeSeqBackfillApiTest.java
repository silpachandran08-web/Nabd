package com.nabd.hms.shared;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.support.ApiTestBase;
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

/** OPS-006: the change_seq backfill job and the NOT NULL step (V4980, V4981). */
class Ops006ChangeSeqBackfillApiTest extends ApiTestBase {

    @Autowired TenantScope tenantScope;
    @Autowired AuditService audit;

    private static final List<String> TABLES = ChangeSeqBackfillJob.TABLES;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    /** Puts the tables back in the "before the backfill" shape: nullable change_seq plus the unvalidated CHECK from V4980. */
    private void relax() throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            for (String t : TABLES) {
                st.execute("ALTER TABLE " + t + " ALTER COLUMN change_seq DROP NOT NULL");
                st.execute("ALTER TABLE " + t + " DROP CONSTRAINT IF EXISTS " + t + "_change_seq_nn");
            }
        }
    }

    /** Re-adds the V4980 unvalidated CHECKs once the NULL-seq rows are in (replica role still enforces CHECKs on insert). */
    private void restoreChecks() throws Exception {
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            for (String t : TABLES) {
                st.execute("ALTER TABLE " + t + " ADD CONSTRAINT " + t + "_change_seq_nn CHECK (change_seq IS NOT NULL) NOT VALID");
            }
        }
    }

    @Test
    void backfillNumbersOldRowsWithoutTouchingThem_signedPrescriptionsStayImmutable_thenNotNull() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "ops006-" + UUID.randomUUID() + "@a.com", "+91981" + (1000000 + (int) (Math.random() * 8_000_000)), false);
        UUID patient = UUID.randomUUID(), entry = UUID.randomUUID(), rx = UUID.randomUUID();
        relax();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) { // rows as they were before V2603: no trigger, no change_seq
            c.setAutoCommit(false);
            st.execute("SET LOCAL session_replication_role = replica");
            st.execute("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES ('" + patient + "','" + t.id() + "','Old Patient','+919811100001','1970-01-01','female')");
            st.execute("INSERT INTO queue_entries (id, encounter_id, current_stage, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number) VALUES ('" + entry + "','" + entry + "','WAITING','" + t.id() + "','" + patient + "','" + doc.id()
                    + "',(SELECT id FROM departments WHERE is_default AND tenant_id = '" + t.id() + "' LIMIT 1), current_date, 1)");
            st.execute("INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, signed_by) VALUES ('" + rx + "','" + t.id() + "','" + entry + "','" + patient + "','"
                    + doc.id() + "','signed', now() - interval '30 days', '" + doc.id() + "')");
            c.commit();
        }
        restoreChecks();
        Map<String, Object> before = su().queryForMap("SELECT change_seq, updated_at, status, signed_at FROM prescriptions WHERE id = ?", rx);
        assertThat(before.get("change_seq")).isNull();
        Object patientUpdated = su().queryForObject("SELECT updated_at FROM patients WHERE id = ?", Object.class, patient);

        // the guard still refuses any real change to a signed prescription, even in backfill mode
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
            jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
            jdbc.update("UPDATE prescriptions SET signed_at = now() WHERE id = ?", rx);
        })).hasMessageContaining("signed and cannot be modified");
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.update("UPDATE prescriptions SET signed_at = now() WHERE id = ?", rx)))
                .hasMessageContaining("signed and cannot be modified");
        assertThatThrownBy(() -> inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT change_seq_backfill_batch('staff', 10)", Integer.class)))
                .hasMessageContaining("not a synced table");

        ChangeSeqBackfillJob job = new ChangeSeqBackfillJob(jdbc, tenantScope, audit);
        Map<String, Integer> done = job.run(t.id());
        assertThat(done.keySet()).containsExactlyElementsOf(TABLES);
        assertThat(done.get("patients")).isEqualTo(1);
        assertThat(done.get("queue_entries")).isEqualTo(1);
        assertThat(done.get("prescriptions")).isEqualTo(1);
        assertThat(job.run(t.id()).values()).as("re-run finds nothing").allMatch(n -> n == 0);

        Map<String, Object> after = su().queryForMap("SELECT change_seq, updated_at, status, signed_at FROM prescriptions WHERE id = ?", rx);
        assertThat(after.get("change_seq")).isNotNull();
        assertThat(after.get("updated_at")).isEqualTo(before.get("updated_at"));
        assertThat(after.get("status")).isEqualTo("signed");
        assertThat(after.get("signed_at")).isEqualTo(before.get("signed_at"));
        assertThat(su().queryForObject("SELECT updated_at FROM patients WHERE id = ?", Object.class, patient)).isEqualTo(patientUpdated);
        assertThat(su().queryForObject("SELECT change_seq FROM patients WHERE id = ?", Long.class, patient)).isNotNull();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'maintenance.change_seq_backfill'", Integer.class, t.id())).isEqualTo(2);

        // a normal write after the backfill numbers the row above the backfilled ones
        long seq = su().queryForObject("SELECT change_seq FROM patients WHERE id = ?", Long.class, patient);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE patients SET name = 'Old Patient B' WHERE id = ?", patient));
        assertThat(su().queryForObject("SELECT change_seq FROM patients WHERE id = ?", Long.class, patient)).isGreaterThan(seq);

        // NOT NULL step: the DB is shared with other test classes that leave unnumbered rows (replica-role seeds), so number every other tenant's rows first
        for (String tbl : TABLES) {
            for (UUID other : su().queryForList("SELECT DISTINCT tenant_id FROM " + tbl + " WHERE change_seq IS NULL", UUID.class)) {
                job.run(other);
            }
        }
        // every table is now clean in this database, so all nine finish and a NULL can no longer be written
        String[] finalized = su().queryForObject("SELECT array_to_string(change_seq_finalize(), ',')", String.class).split(",");
        assertThat(finalized).containsExactlyInAnyOrderElementsOf(TABLES);
        assertThat(su().queryForObject("SELECT count(*) FROM pg_attribute WHERE attname = 'change_seq' AND attnotnull AND attrelid::regclass::text = ANY (?)", Integer.class,
                (Object) TABLES.toArray(new String[0]))).isEqualTo(TABLES.size());
        assertThat(su().queryForObject("SELECT count(*) FROM pg_constraint WHERE conname LIKE '%_change_seq_nn'", Integer.class)).isZero();
    }

    @Test
    void finalizeLeavesATableWithNullRowsAlone() throws Exception {
        SeededTenant t = seedTenant();
        relax();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL session_replication_role = replica");
            st.execute("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES ('" + t.id() + "','Unnumbered','+919811100002','1970-01-01','male')");
            c.commit();
        }
        restoreChecks();
        List<String> done = List.of(su().queryForObject("SELECT array_to_string(change_seq_finalize(), ',')", String.class).split(","));
        assertThat(done).doesNotContain("patients").contains("vitals", "invoices");
        assertThat(su().queryForObject("SELECT count(*) FROM pg_constraint WHERE conname = 'patients_change_seq_nn' AND NOT convalidated", Integer.class)).isEqualTo(1);
        assertThat(new ChangeSeqBackfillJob(jdbc, tenantScope, audit).run(t.id()).get("patients")).isEqualTo(1);
        assertThat(List.of(su().queryForObject("SELECT array_to_string(change_seq_finalize(), ',')", String.class).split(","))).containsAll(TABLES);
    }

    /** V4980 rebuilds the signed-is-final guard on the V4930/V3930 body: routing and sensitivity still pass, content still raises. */
    @Test
    void signedPrescription_routingAndSensitivityStillUpdate_contentStillRaises_withAndWithoutBackfillFlag() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedFullAccessRole(t.id()), "ops006g-" + UUID.randomUUID() + "@a.com", "+91982" + (1000000 + (int) (Math.random() * 8_000_000)), false);
        UUID patient = UUID.randomUUID(), entry = UUID.randomUUID(), rx = UUID.randomUUID();
        try (Connection c = superuserConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL session_replication_role = replica");
            st.execute("INSERT INTO patients (id, tenant_id, name, phone, dob, gender, change_seq) VALUES ('" + patient + "','" + t.id() + "','Guard Patient','+919811100003','1970-01-01','female', nextval('change_seq_global'))");
            st.execute("INSERT INTO queue_entries (id, encounter_id, current_stage, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, change_seq) VALUES ('" + entry + "','" + entry + "','WAITING','" + t.id() + "','" + patient + "','" + doc.id()
                    + "',(SELECT id FROM departments WHERE is_default AND tenant_id = '" + t.id() + "' LIMIT 1), current_date, 1, nextval('change_seq_global'))");
            st.execute("INSERT INTO prescriptions (id, tenant_id, queue_entry_id, patient_id, doctor_id, status, signed_at, signed_by, change_seq) VALUES ('" + rx + "','" + t.id() + "','" + entry + "','" + patient + "','"
                    + doc.id() + "','signed', now() - interval '1 day', '" + doc.id() + "', nextval('change_seq_global'))");
            c.commit();
        }
        inTenantTx(t.id(), () -> jdbc.update("UPDATE prescriptions SET routing_choice = 'patient_choice', routing_recorded_by = ?, routing_recorded_at = now() WHERE id = ?", doc.id(), rx));
        inTenantTx(t.id(), () -> jdbc.update("UPDATE prescriptions SET sensitivity = ARRAY['mental_health']::text[] WHERE id = ?", rx));
        assertThat(su().queryForObject("SELECT routing_choice FROM prescriptions WHERE id = ?", String.class, rx)).isEqualTo("patient_choice");
        for (boolean flag : new boolean[] {false, true}) {
            assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
                if (flag) jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
                jdbc.update("UPDATE prescriptions SET signed_at = now() WHERE id = ?", rx);
            })).hasMessageContaining("signed and cannot be modified");
            assertThatThrownBy(() -> inTenantTx(t.id(), () -> {
                if (flag) jdbc.execute("SET LOCAL nabd.change_seq_backfill = 'on'");
                jdbc.update("UPDATE prescriptions SET status = 'draft' WHERE id = ?", rx);
            })).hasMessageContaining("signed and cannot be modified");
        }
    }
}
