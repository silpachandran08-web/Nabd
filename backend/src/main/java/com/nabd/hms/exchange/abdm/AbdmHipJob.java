package com.nabd.hms.exchange.abdm;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** IDC-058: every 30 seconds, for every tenant: escalate and time out reviews, retry due pushes, send the transfer notifications. A failing tenant does not stop the others. */
@Component
class AbdmHipJob {

    private static final Logger log = LoggerFactory.getLogger(AbdmHipJob.class);

    private final JdbcTemplate jdbc;
    private final AbdmHipService service;

    AbdmHipJob(JdbcTemplate jdbc, AbdmHipService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.exchange.abdm.interval-ms:30000}", initialDelayString = "${app.exchange.abdm.interval-ms:30000}")
    @SchedulerLock(name = "abdm-hip-requests", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    void runOnce() {
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                service.runTenant(tenantId);
            } catch (RuntimeException e) {
                log.warn("abdm hip pass failed for tenant {} ({}); the next run retries", tenantId, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
    }
}
