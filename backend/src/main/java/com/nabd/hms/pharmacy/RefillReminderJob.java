package com.nabd.hms.pharmacy;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** PHL-031: every 15 minutes, refill reminders that are due go to the notification port, which applies the clinic's send window. */
@Component
public class RefillReminderJob {

    private static final Logger log = LoggerFactory.getLogger(RefillReminderJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final RefillService service;

    RefillReminderJob(JdbcTemplate jdbc, TenantScope tenantScope, RefillService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.pharmacy.refill-reminder-interval-ms:900000}", initialDelayString = "${app.pharmacy.refill-reminder-interval-ms:900000}")
    @SchedulerLock(name = "pharmacy-refill-reminder", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant rolls back and the next run retries it. Returns the number of reminders sent. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::remindDue);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("refill reminders failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
