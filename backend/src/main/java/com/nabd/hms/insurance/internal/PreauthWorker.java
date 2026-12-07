package com.nabd.hms.insurance.internal;

import com.nabd.hms.common.ClinicClock;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * FIN-037: every few seconds, the clinics with a queued pre-auth or a poll due (preauth_due_tenants, a definer that returns clinic ids
 * only) are each run in their own scope, so a request reaches the partner well inside 30 seconds and a down partner only means "retry later".
 */
@Component
public class PreauthWorker {

    private static final Logger log = LoggerFactory.getLogger(PreauthWorker.class);

    private final JdbcTemplate jdbc;
    private final PreauthService service;
    private final ClinicClock clock;

    PreauthWorker(JdbcTemplate jdbc, PreauthService service, ClinicClock clock) {
        this.jdbc = jdbc;
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.insurance.preauth.worker-ms:10000}", initialDelayString = "${app.insurance.preauth.worker-ms:10000}")
    @SchedulerLock(name = "insurance-preauth-worker", lockAtMostFor = "PT10M")
    void run() {
        runOnce();
    }

    /** Returns the number of partner calls made. */
    public int runOnce() {
        int calls = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT tenant_id FROM preauth_due_tenants(?)", UUID.class, java.sql.Timestamp.from(clock.now()))) {
            try {
                calls += service.processDue(tenantId);
            } catch (RuntimeException e) {
                log.error("pre-auth worker failed for tenant {}: {}", tenantId, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return calls;
    }
}
