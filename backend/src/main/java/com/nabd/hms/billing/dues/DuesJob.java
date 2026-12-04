package com.nabd.hms.billing.dues;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** FIN-014: daily, per clinic that switched it on, the automatic dues reminders and the owner's leakage digest.
 * shortcut: one fixed server-time run a day (10:00); a per-clinic send time can follow when owners ask. One clinic failing never stops the others. */
@Component
public class DuesJob {

    private static final Logger log = LoggerFactory.getLogger(DuesJob.class);

    private final DuesRepository repo;
    private final TenantScope tenantScope;
    private final DuesService service;

    DuesJob(DuesRepository repo, TenantScope tenantScope, DuesService service) {
        this.repo = repo;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.billing.dues-cron:0 0 10 * * *}")
    @SchedulerLock(name = "billing-dues-automation", lockAtMostFor = "PT30M")
    public void scheduled() {
        run();
    }

    /** @return clinics with an automation on that were processed without error */
    public int run() {
        int ok = 0;
        // shortcut: every active clinic is read once a day; narrow it (e.g. a cross-tenant flag column on tenants) if the clinic count grows large
        for (UUID tenantId : repo.activeTenants()) {
            try {
                if (Boolean.TRUE.equals(tenantScope.run(tenantId, () -> service.automate(tenantId)))) {
                    ok++;
                }
            } catch (RuntimeException e) {
                log.warn("dues automation failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return ok;
    }
}
