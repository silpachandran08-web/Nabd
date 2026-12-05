package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/**
 * CLN-034: hourly at :35, projects every clinic's previous two days of rx_alert_events into alert_rollups_daily so the figures
 * are in place by 06:00 clinic time whatever the zone. Before 06:00 local every run recomputes (late decisions are picked up);
 * after that it only catches up a day that was missed. Idempotent. One clinic failing never stops the others; ids only in logs.
 */
@Component
public class AlertRollupJob {

    static final int READY_BY_HOUR = 6;
    private static final Logger log = LoggerFactory.getLogger(AlertRollupJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final AlertAnalyticsRepository repo;
    private final ClinicClock clock;

    AlertRollupJob(JdbcTemplate jdbc, TenantScope tenantScope, AlertAnalyticsRepository repo, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.repo = repo;
        this.clock = clock;
    }

    @Scheduled(cron = "${app.alert-rollup.cron:0 35 * * * *}")
    @SchedulerLock(name = "cln-alert-rollup", lockAtMostFor = "PT30M")
    public void scheduled() {
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants WHERE status IN ('trialing', 'active', 'overdue')", UUID.class)) {
            try {
                refresh(tenantId);
            } catch (RuntimeException e) {
                log.warn("alert rollup failed for tenant {}; the next run retries", tenantId, e);
            }
        }
    }

    /** @return the number of days recomputed */
    public int refresh(UUID tenantId) {
        return tenantScope.run(tenantId, () -> {
            ZoneId zone = clock.zone(tenantId);
            LocalDate today = clock.today(zone);
            boolean night = clock.now().atZone(zone).getHour() < READY_BY_HOUR;
            int n = 0;
            for (int back = 1; back <= 2; back++) {
                LocalDate day = today.minusDays(back);
                if (night || !repo.projected(tenantId, day)) {
                    repo.refreshDay(tenantId, day, ClinicClock.startOf(day, zone), ClinicClock.startOf(day.plusDays(1), zone));
                    n++;
                }
            }
            return n;
        });
    }
}
