package com.nabd.hms.nursing;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-016: every minute, open clinical inbox items past their SLA are flagged (once) and the charge nurse's topic is told. */
@Component
public class ClinicalInboxSlaJob {

    private static final Logger log = LoggerFactory.getLogger(ClinicalInboxSlaJob.class);

    private final JdbcTemplate jdbc;
    private final ClinicalInboxService service;

    ClinicalInboxSlaJob(JdbcTemplate jdbc, ClinicalInboxService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.nursing.clinical-inbox-sla-interval-ms:60000}", initialDelayString = "${app.nursing.clinical-inbox-sla-interval-ms:60000}")
    @SchedulerLock(name = "clinical-inbox-sla", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += service.flagBreached(tenantId);
            } catch (RuntimeException e) {
                log.warn("clinical inbox SLA pass failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
