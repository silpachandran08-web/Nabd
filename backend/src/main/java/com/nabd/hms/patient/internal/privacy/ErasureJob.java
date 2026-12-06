package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PLT-048: the erasure worker. It only touches requests that carry an owner's approval and whose 48-hour notice has elapsed
 * (the service re-checks both in SQL; this class decides nothing). Each module runs in its own transaction; a failure is recorded in
 * a new one and the request stays 'in_progress'. Logs carry ids and the exception class only.
 */
@Component
public class ErasureJob {

    private static final Logger log = LoggerFactory.getLogger(ErasureJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ErasureService erasure;
    private final ClinicClock clock;

    ErasureJob(JdbcTemplate jdbc, TenantScope tenantScope, ErasureService erasure, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.erasure = erasure;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.erasure.interval-ms:60000}", initialDelayString = "${app.erasure.interval-ms:60000}")
    @SchedulerLock(name = "erasure", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce(clock.now());
    }

    /** One pass over every clinic at {@code now} (injected so a test can stand after the notice period); returns the requests completed. */
    public int runOnce(Instant now) {
        int done = 0;
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                done += runFor(tenant, now);
            } catch (RuntimeException e) {
                log.warn("erasure pass of clinic {} failed ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return done;
    }

    public int runFor(UUID tenant, Instant now) {
        tenantScope.run(tenant, erasure::tellHolds);
        int done = 0;
        for (UUID id : tenantScope.run(tenant, () -> erasure.due(now))) {
            try {
                if (execute(tenant, id, now)) {
                    done++;
                }
            } catch (RuntimeException e) {
                log.warn("erasure {} of clinic {} not finished ({})", id, tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return done;
    }

    private boolean execute(UUID tenant, UUID id, Instant now) {
        ErasureService.Plan plan = tenantScope.run(tenant, () -> erasure.begin(id, now));
        if (plan == null) {
            return false;
        }
        for (String module : plan.modules()) {
            try {
                if (!tenantScope.run(tenant, () -> erasure.runStep(id, module, now))) {
                    return false; // a hold appeared
                }
            } catch (RuntimeException e) {
                log.warn("erasure {} module {} failed ({})", id, module, e.getClass().getSimpleName()); // log-phi-ok: exception class name
                tenantScope.run(tenant, () -> erasure.stepFailed(id, module, e, now));
            }
        }
        try {
            return tenantScope.run(tenant, () -> erasure.finish(id, now));
        } catch (ErasureService.StepFailure e) {
            tenantScope.run(tenant, () -> erasure.stepFailed(id, e.module, e, now));
        } catch (RuntimeException e) {
            log.warn("erasure {} final step failed ({})", id, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            tenantScope.run(tenant, () -> erasure.stepFailed(id, ErasureService.LAST_MODULE, e, now));
        }
        return false;
    }
}
