package com.nabd.hms.exchange;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** PHL-051: every minute, the due lab exchange submissions of every tenant are sent (so a release reaches the exchange within the first pass, well inside 5 minutes). */
@Component
class LabExchangeJob {

    private static final Logger log = LoggerFactory.getLogger(LabExchangeJob.class);

    private final JdbcTemplate jdbc;
    private final LabExchangeService service;

    LabExchangeJob(JdbcTemplate jdbc, LabExchangeService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.exchange.lab-submit-interval-ms:60000}", initialDelayString = "${app.exchange.lab-submit-interval-ms:60000}")
    @SchedulerLock(name = "lab-exchange-submit", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others. Returns the number of acknowledged submissions. */
    int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += service.runTenant(tenantId);
            } catch (RuntimeException e) {
                log.warn("lab exchange pass failed for tenant {} ({}); the next run retries", tenantId, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
        return n;
    }
}
