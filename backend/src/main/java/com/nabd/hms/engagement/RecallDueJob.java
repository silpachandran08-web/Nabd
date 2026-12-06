package com.nabd.hms.engagement;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** COM-054: every morning, requests the due-recall messages of every clinic (one clinic failing rolls back alone; the next run retries it). */
@Component
public class RecallDueJob {

    private static final Logger log = LoggerFactory.getLogger(RecallDueJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final RecallDueService service;

    RecallDueJob(JdbcTemplate jdbc, TenantScope tenantScope, RecallDueService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.engagement.recall-due-cron:0 0 9 * * *}")
    @SchedulerLock(name = "engagement-recall-due", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all clinics; returns the messages requested. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, () -> service.run(tenantId));
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("recall due pass failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
