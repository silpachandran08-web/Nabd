package com.nabd.hms.exchange.abdm;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** IDC-059: every 30 seconds, for every tenant: retry due gateway calls of HIU requests, expire open ones and erase stored outside records whose time has come. A failing tenant does not stop the others. */
@Component
class AbdmHiuJob {

    private static final Logger log = LoggerFactory.getLogger(AbdmHiuJob.class);

    private final JdbcTemplate jdbc;
    private final AbdmHiuService service;

    AbdmHiuJob(JdbcTemplate jdbc, AbdmHiuService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.exchange.abdm.interval-ms:30000}", initialDelayString = "${app.exchange.abdm.interval-ms:30000}")
    @SchedulerLock(name = "abdm-hiu-requests", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    void runOnce() {
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                service.runTenant(tenantId);
            } catch (RuntimeException e) {
                log.warn("abdm hiu pass failed for tenant {} ({}); the next run retries", tenantId, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
    }
}
