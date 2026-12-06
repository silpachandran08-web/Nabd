package com.nabd.hms.specialty;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-052: every 30 minutes, guardians of children with a dose due soon or overdue get one reminder (the notification port applies the send window). */
@Component
public class VaccineScheduleJob {

    private static final Logger log = LoggerFactory.getLogger(VaccineScheduleJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final VaccineScheduleService service;

    VaccineScheduleJob(JdbcTemplate jdbc, TenantScope tenantScope, VaccineScheduleService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.specialty.vaccine-reminder-interval-ms:1800000}", initialDelayString = "${app.specialty.vaccine-reminder-interval-ms:1800000}")
    @SchedulerLock(name = "specialty-vaccine-reminder", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant rolls back and the next run retries it. Returns the number of reminders asked for. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::remindDue);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("vaccine reminders failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
