package com.nabd.hms.engagement;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/** COM-058: every 10 minutes, escalates the complaints of every clinic that missed their level's deadline (one clinic failing rolls back alone; the next pass retries it). Logs carry ids only. */
@Component
public class ComplaintSlaJob {

    private static final Logger log = LoggerFactory.getLogger(ComplaintSlaJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ComplaintService service;
    private final ClinicClock clock;

    ComplaintSlaJob(JdbcTemplate jdbc, TenantScope tenantScope, ComplaintService service, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.complaints.sla-interval-ms:600000}", initialDelayString = "${app.complaints.sla-interval-ms:600000}")
    @SchedulerLock(name = "engagement-complaint-sla", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce(clock.now());
    }

    /** One clinic's pass (a test stands at any point of its deadlines without touching the others). */
    public int runFor(UUID tenant, Instant now) {
        Integer n = tenantScope.run(tenant, () -> service.escalateOverdue(now));
        return n == null ? 0 : n;
    }

    /** One pass at {@code now} (injected so a test can stand past a deadline); returns the complaints escalated. */
    public int runOnce(Instant now) {
        int n = 0;
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += tenantScope.run(tenant, () -> service.escalateOverdue(now));
            } catch (RuntimeException e) {
                log.warn("complaint SLA pass failed for clinic {} ({}); the next pass retries", tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return n;
    }
}
