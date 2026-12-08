package com.nabd.hms.billing;

import com.nabd.hms.common.ClinicClock;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.UUID;

/** FIN-022: every morning, per clinic, fetch the gateway's payouts of the last few settlement days (T+1/T+2 plus a day or two for a missed run) and match them.
 * Idempotent per settlement id, so overlapping days and a repeated or concurrent run change nothing. shortcut: walks every active tenant, upgrade to a list of tenants with a connected gateway when tenant count makes this slow. */
@Component
class SettlementSyncJob {

    private static final Logger log = LoggerFactory.getLogger(SettlementSyncJob.class);

    private final JdbcTemplate jdbc;
    private final SettlementService service;
    private final ClinicClock clock;
    private final int days;

    SettlementSyncJob(JdbcTemplate jdbc, SettlementService service, ClinicClock clock, @Value("${app.billing.settlement-days:3}") int days) {
        this.jdbc = jdbc;
        this.service = service;
        this.clock = clock;
        this.days = days;
    }

    @Scheduled(cron = "${app.billing.settlement-sync-cron:0 0 6 * * *}")
    @SchedulerLock(name = "fin022-settlement-sync", lockAtMostFor = "PT1H")
    public void runAll() {
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants WHERE status = 'active'", UUID.class)) {
            try {
                LocalDate today = clock.today(tenant);
                for (int d = 1; d <= days; d++) {
                    service.sync(tenant, today.minusDays(d));
                }
            } catch (RuntimeException e) {
                log.error("settlement sync of tenant {} failed and will be retried on the next run ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: tenant id and exception class
            }
        }
    }
}
