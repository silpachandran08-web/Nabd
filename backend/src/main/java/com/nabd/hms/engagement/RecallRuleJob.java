package com.nabd.hms.engagement;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** COM-053: nightly, creates recall orders from the rules' triggers for every clinic (one clinic failing rolls back alone; the next night retries it). */
@Component
public class RecallRuleJob {

    private static final Logger log = LoggerFactory.getLogger(RecallRuleJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final RecallTriggerService service;

    RecallRuleJob(JdbcTemplate jdbc, TenantScope tenantScope, RecallTriggerService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.engagement.recall-rules-cron:0 30 2 * * *}")
    @SchedulerLock(name = "engagement-recall-rules", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all clinics; returns the orders created. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, () -> service.run(tenantId));
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("recall rules failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
