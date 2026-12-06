package com.nabd.hms.nursing;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-017: every minute, nursing tasks still unacknowledged after their due time plus the delay are escalated (once) to the charge nurse. */
@Component
public class NursingTaskEscalationJob {

    private static final Logger log = LoggerFactory.getLogger(NursingTaskEscalationJob.class);

    private final JdbcTemplate jdbc;
    private final NursingTaskService service;

    NursingTaskEscalationJob(JdbcTemplate jdbc, NursingTaskService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.nursing.task-escalation-interval-ms:60000}", initialDelayString = "${app.nursing.task-escalation-interval-ms:60000}")
    @SchedulerLock(name = "nursing-task-escalation", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += service.escalateOverdue(tenantId);
            } catch (RuntimeException e) {
                log.warn("nursing task escalation failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
