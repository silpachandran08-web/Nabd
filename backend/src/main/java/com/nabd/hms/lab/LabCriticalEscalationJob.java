package com.nabd.hms.lab;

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

/** PHL-050: every 30 s, due escalation steps of open critical alerts run. At-least-once: the step state is in the database, so a rerun repeats nothing. */
@Component
public class LabCriticalEscalationJob {

    private static final Logger log = LoggerFactory.getLogger(LabCriticalEscalationJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final LabCriticalService service;
    private final ClinicClock clock;

    LabCriticalEscalationJob(JdbcTemplate jdbc, TenantScope tenantScope, LabCriticalService service, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.lab.critical-escalation-interval-ms:30000}", initialDelayString = "${app.lab.critical-escalation-interval-ms:30000}")
    @SchedulerLock(name = "lab-critical-escalation", lockAtMostFor = "PT2M")
    public void scheduled() {
        runOnce(clock.now());
    }

    /** One pass over all tenants at the given time; a failing tenant does not stop the others. Returns the number of steps run. */
    public int runOnce(Instant now) {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, () -> service.runDue(now));
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("critical escalation failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
