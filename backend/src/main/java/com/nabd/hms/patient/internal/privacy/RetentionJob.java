package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * PLT-049: the nightly retention pass over every clinic. Each clinic runs in its own transaction and tenant scope; a clinic that fails
 * is recorded (errors = 1, no detail beyond the exception class in the log) and the next one still runs. Never marks work done early:
 * see {@link RetentionService}.
 */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final RetentionService retention;
    private final ClinicClock clock;

    RetentionJob(JdbcTemplate jdbc, TenantScope tenantScope, RetentionService retention, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.retention = retention;
        this.clock = clock;
    }

    @Scheduled(cron = "${app.retention.cron:0 30 2 * * *}")
    @SchedulerLock(name = "retention", lockAtMostFor = "PT2H")
    public void scheduled() {
        runOnce(clock.now());
    }

    /** One pass at {@code now} (injected so a test can stand after a clock's due date); returns the clinics that failed. */
    public int runOnce(Instant now) {
        int failed = 0;
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                tenantScope.run(tenant, () -> retention.runFor(now));
            } catch (RuntimeException e) {
                failed++;
                log.warn("retention pass of clinic {} failed ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
                try {
                    tenantScope.run(tenant, () -> jdbc.update("INSERT INTO retention_runs (tenant_id, run_at, errors) VALUES (?,?,1)", tenant, Timestamp.from(now)));
                } catch (RuntimeException e2) {
                    log.warn("retention failure of clinic {} not recorded ({})", tenant, e2.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
            }
        }
        return failed;
    }
}
