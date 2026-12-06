package com.nabd.hms.clinical;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** COM-047: every few minutes, offers the pre-visit form for the new bookings of every clinic that switched it on (one clinic failing rolls back alone; the next run retries it). */
@Component
public class IntakeOfferJob {

    private static final Logger log = LoggerFactory.getLogger(IntakeOfferJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final IntakeService service;

    IntakeOfferJob(JdbcTemplate jdbc, TenantScope tenantScope, IntakeService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.clinical.intake-offer-cron:0 */5 * * * *}")
    @SchedulerLock(name = "clinical-intake-offer", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all clinics (each checks its own switch under its own row-level security); returns the offers requested. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::sweep);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("intake offer pass failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
