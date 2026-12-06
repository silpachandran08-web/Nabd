package com.nabd.hms.queue;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-058: every minute, release the video slots whose 15-minute payment hold ran out and send the confirmation / "released" notices. */
@Component
public class TeleconsultHoldJob {

    private static final Logger log = LoggerFactory.getLogger(TeleconsultHoldJob.class);

    private final JdbcTemplate jdbc;
    private final TeleconsultService service;

    TeleconsultHoldJob(JdbcTemplate jdbc, TeleconsultService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.teleconsult.sweep-interval-ms:60000}", initialDelayString = "${app.teleconsult.sweep-interval-ms:60000}")
    @SchedulerLock(name = "teleconsult-hold-sweep", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all clinics; a failing clinic does not stop the others. Returns the holds released. */
    public int runOnce() {
        int released = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                released += service.sweep(tenantId);
            } catch (RuntimeException e) {
                log.warn("teleconsult sweep failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return released;
    }
}
