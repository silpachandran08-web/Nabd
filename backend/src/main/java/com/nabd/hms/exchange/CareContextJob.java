package com.nabd.hms.exchange;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** IDC-057: every minute, the due ABDM care contexts of every tenant are linked at the gateway (a closed visit is linked in the first pass, well inside 5 minutes). */
@Component
class CareContextJob {

    private static final Logger log = LoggerFactory.getLogger(CareContextJob.class);

    private final JdbcTemplate jdbc;
    private final CareContextService service;

    CareContextJob(JdbcTemplate jdbc, CareContextService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.exchange.care-context-interval-ms:60000}", initialDelayString = "${app.exchange.care-context-interval-ms:60000}")
    @SchedulerLock(name = "abdm-care-context-link", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others. Returns the number of acknowledged care contexts. */
    int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += service.runTenant(tenantId);
            } catch (RuntimeException e) {
                log.warn("care context pass failed for tenant {} ({}); the next run retries", tenantId, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
        return n;
    }
}
