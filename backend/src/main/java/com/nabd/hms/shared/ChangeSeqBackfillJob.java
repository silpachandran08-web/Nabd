package com.nabd.hms.shared;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantScope;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OPS-006 / DP-19: numbers the rows V2603 left with change_seq NULL, online and per tenant. Each batch is its own short
 * transaction (writes are never blocked; rows another writer holds are skipped and picked up by the next pass) and goes
 * through change_seq_backfill_batch (V4980), which keeps updated_at and every other column as they were. The tables are
 * written by their own modules; this job only calls that one database function. Re-runnable: numbered rows no longer match.
 * After it reports 0 rows left everywhere, run change_seq_finalize() as the migration owner (V4981) for the NOT NULL step.
 * Enable with app.maintenance.change-seq-backfill.enabled=true (runs once at startup, then leave it off).
 */
@Component
@ConditionalOnProperty("app.maintenance.change-seq-backfill.enabled")
public class ChangeSeqBackfillJob implements ApplicationRunner {

    static final int BATCH = 2_000; // each batch must finish inside the nabd_app role's 5 s statement_timeout
    static final List<String> TABLES = List.of("queue_entries", "appointments", "invoices", "prescriptions", "vitals",
            "waitlist_entries", "procedure_orders", "administration_orders", "patients");

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final AuditService audit;

    ChangeSeqBackfillJob(JdbcTemplate jdbc, TenantScope tenantScope, AuditService audit) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.audit = audit;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            run(tenantId);
        }
    }

    /** @return rows numbered per table for this tenant. */
    public Map<String, Integer> run(UUID tenantId) {
        Map<String, Integer> done = new LinkedHashMap<>();
        for (String table : TABLES) {
            int rows = 0, n;
            do {
                n = tenantScope.run(tenantId, () -> jdbc.queryForObject("SELECT change_seq_backfill_batch(?, ?)", Integer.class, table, BATCH));
                rows += n;
            } while (n == BATCH);
            done.put(table, rows);
        }
        tenantScope.run(tenantId, () -> audit.record(tenantId, "system", null, "System", "System", null,
                "maintenance.change_seq_backfill", "change_seq", null, null, Map.of("rowsNumbered", Map.copyOf(done))));
        return done;
    }
}
