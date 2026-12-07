package com.nabd.hms.lab;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** PHL-049: every minute, withheld non-sensitive reports past the tenant's N-hour timer go to the patient. */
@Component
public class LabReportReleaseJob {

    private static final Logger log = LoggerFactory.getLogger(LabReportReleaseJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final LabReportService service;

    LabReportReleaseJob(JdbcTemplate jdbc, TenantScope tenantScope, LabReportService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.lab.report-release-interval-ms:60000}", initialDelayString = "${app.lab.report-release-interval-ms:60000}")
    @SchedulerLock(name = "lab-report-release", lockAtMostFor = "PT5M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others. Returns the number of reports released. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::releaseDue);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("lab report timer failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
