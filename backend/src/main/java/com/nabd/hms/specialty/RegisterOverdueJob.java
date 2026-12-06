package com.nabd.hms.specialty;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-046: hourly, chronic-register reviews that are 14 days late become a recall (and an event) once each. */
@Component
public class RegisterOverdueJob {

    private static final Logger log = LoggerFactory.getLogger(RegisterOverdueJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final RegisterService service;

    RegisterOverdueJob(JdbcTemplate jdbc, TenantScope tenantScope, RegisterService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.specialty.register-overdue-interval-ms:3600000}", initialDelayString = "${app.specialty.register-overdue-interval-ms:3600000}")
    @SchedulerLock(name = "specialty-register-overdue", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant rolls back and the next run retries it. Returns the number of recalls asked for. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, () -> service.remindOverdue(tenantId));
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("register overdue pass failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
