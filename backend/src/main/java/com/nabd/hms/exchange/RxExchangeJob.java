package com.nabd.hms.exchange;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-028: every 15 seconds the due prescription submissions of every tenant are built and sent (a signed Rx has its bundle well inside 60 seconds). */
@Component
class RxExchangeJob {

    private static final Logger log = LoggerFactory.getLogger(RxExchangeJob.class);

    private final JdbcTemplate jdbc;
    private final RxExchangeService service;

    RxExchangeJob(JdbcTemplate jdbc, RxExchangeService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.exchange.rx-submit-interval-ms:15000}", initialDelayString = "${app.exchange.rx-submit-interval-ms:15000}")
    @SchedulerLock(name = "rx-exchange-submit", lockAtMostFor = "PT10M")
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
                log.warn("rx exchange pass failed for tenant {} ({}); the next run retries", tenantId, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
        return n;
    }
}
