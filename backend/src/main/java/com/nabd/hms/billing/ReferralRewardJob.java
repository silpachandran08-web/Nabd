package com.nabd.hms.billing;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.engagement.api.ReferralRewards;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** COM-059: hourly, issues the referral credits whose friend's first visit is now paid (so a reward lands within the hour). One attribution failing rolls back alone; the next run retries it. */
@Component
public class ReferralRewardJob {

    private static final Logger log = LoggerFactory.getLogger(ReferralRewardJob.class);
    static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ReferralRewardService service;

    ReferralRewardJob(JdbcTemplate jdbc, TenantScope tenantScope, ReferralRewardService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.billing.referral-reward-cron:0 10 * * * *}")
    @SchedulerLock(name = "billing-referral-rewards", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over every clinic (waiting() is empty while its programme is off); returns the credits issued. */
    public int runOnce() {
        int issued = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                List<ReferralRewards.Waiting> waiting = tenantScope.run(tenantId, () -> service.waiting(BATCH));
                for (ReferralRewards.Waiting w : waiting) {
                    try {
                        if (Boolean.TRUE.equals(tenantScope.run(tenantId, () -> service.process(tenantId, w)))) issued++;
                    } catch (RuntimeException e) {
                        log.warn("referral reward {} failed for tenant {}; the next run retries it", w.attributionId(), tenantId, e);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("referral reward pass failed for tenant {}; the next run retries it", tenantId, e);
            }
        }
        return issued;
    }
}
