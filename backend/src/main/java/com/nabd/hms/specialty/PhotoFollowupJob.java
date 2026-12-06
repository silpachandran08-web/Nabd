package com.nabd.hms.specialty;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** CLN-049: every 30 minutes, patients whose photo follow-up is due get one reminder (the notification port applies the send window). */
@Component
public class PhotoFollowupJob {

    private static final Logger log = LoggerFactory.getLogger(PhotoFollowupJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final DermService service;

    PhotoFollowupJob(JdbcTemplate jdbc, TenantScope tenantScope, DermService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.specialty.photo-followup-interval-ms:1800000}", initialDelayString = "${app.specialty.photo-followup-interval-ms:1800000}")
    @SchedulerLock(name = "specialty-photo-followup", lockAtMostFor = "PT10M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant rolls back and the next run retries it. Returns the number of reminders asked for. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::remindDue);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("photo follow-up reminders failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
