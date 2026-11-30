package com.nabd.hms.clinical;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.platform.tenant.TenantRegionService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * IDC-028 AC4: labels the clinical rows written before labelling existed. Per tenant and resource it walks the table in id
 * order, one batch per transaction, and checkpoints the last id in sensitivity_backfill_progress (row-locked), so a stopped
 * run resumes where it left off and a finished resource is skipped. Labelling only ever adds floor labels (SensitivityLabeler).
 */
@Component
class SensitivityBackfillJob {

    private static final Logger log = LoggerFactory.getLogger(SensitivityBackfillJob.class);
    static final int BATCH = 500;

    private final JdbcTemplate jdbc;
    private final SensitivityLabeler labeler;
    private final TenantScope tenantScope;
    private final TenantRegionService tenants;
    private final RegionRules regions;

    SensitivityBackfillJob(JdbcTemplate jdbc, SensitivityLabeler labeler, TenantScope tenantScope, TenantRegionService tenants, RegionRules regions) {
        this.jdbc = jdbc;
        this.labeler = labeler;
        this.tenantScope = tenantScope;
        this.tenants = tenants;
        this.regions = regions;
    }

    @Scheduled(cron = "${app.sensitivity.backfill.cron:0 */10 * * * *}")
    @SchedulerLock(name = "sensitivity-backfill", lockAtMostFor = "PT30M")
    public void scheduled() {
        for (RegionRules.Region region : regions.all()) {
            for (UUID tenant : tenants.tenantIdsIn(region.code())) {
                try {
                    run(tenant, BATCH, Integer.MAX_VALUE);
                } catch (RuntimeException e) {
                    log.warn("sensitivity backfill failed for tenant {}", tenant);
                }
            }
        }
    }

    /** Up to maxBatches batches of one tenant (all resources in order); returns the rows looked at. */
    int run(UUID tenantId, int batchSize, int maxBatches) {
        int rows = 0;
        int batches = 0;
        for (SensitivityLabeler.Resource r : SensitivityLabeler.Resource.values()) {
            while (batches < maxBatches) {
                Integer n = tenantScope.run(tenantId, () -> batch(tenantId, r, batchSize));
                if (n < 0) break; // resource finished
                rows += n;
                batches++;
            }
        }
        return rows;
    }

    /** One transaction: lock the checkpoint, label the next ids, move the checkpoint. -1 when the resource is already done. */
    private int batch(UUID tenantId, SensitivityLabeler.Resource r, int batchSize) {
        jdbc.update("INSERT INTO sensitivity_backfill_progress (tenant_id, resource) VALUES (?, ?) ON CONFLICT DO NOTHING", tenantId, r.path);
        var p = jdbc.queryForMap("SELECT last_id, finished_at FROM sensitivity_backfill_progress WHERE tenant_id = ? AND resource = ? FOR UPDATE",
                tenantId, r.path);
        if (p.get("finished_at") != null) {
            return -1;
        }
        UUID last = (UUID) p.get("last_id");
        List<UUID> ids = last == null
                ? jdbc.queryForList("SELECT id FROM " + r.table + " WHERE tenant_id = ? ORDER BY id LIMIT ?", UUID.class, tenantId, batchSize)
                : jdbc.queryForList("SELECT id FROM " + r.table + " WHERE tenant_id = ? AND id > ? ORDER BY id LIMIT ?", UUID.class, tenantId, last, batchSize);
        ids.forEach(id -> labeler.label(tenantId, r, id));
        jdbc.update("UPDATE sensitivity_backfill_progress SET last_id = coalesce(?, last_id), rows_done = rows_done + ?, "
                        + "finished_at = CASE WHEN ? THEN now() END WHERE tenant_id = ? AND resource = ?",
                ids.isEmpty() ? null : ids.get(ids.size() - 1), ids.size(), ids.size() < batchSize, tenantId, r.path);
        return ids.size();
    }
}
