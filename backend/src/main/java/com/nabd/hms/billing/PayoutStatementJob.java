package com.nabd.hms.billing;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.util.UUID;

/** FIN-033: on the 1st (03:30 server time) builds last clinic month's draft payout statements, per clinic in its own tenant scope.
 * A rebuild of a draft is idempotent and approved statements are never touched, so a repeated or concurrent run is harmless. */
@Component
class PayoutStatementJob {

    private static final Logger log = LoggerFactory.getLogger(PayoutStatementJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final PayoutService service;
    private final ClinicClock clock;

    PayoutStatementJob(JdbcTemplate jdbc, TenantScope tenantScope, PayoutService service, ClinicClock clock) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(cron = "${app.billing.payout-statement-cron:0 30 3 1 * *}")
    @SchedulerLock(name = "fin033-payout-statements", lockAtMostFor = "PT1H")
    public void runAll() {
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants WHERE status = 'active'", UUID.class)) {
            try {
                String month = YearMonth.from(clock.today(tenant)).minusMonths(1).toString();
                tenantScope.run(tenant, () -> service.generate(month));
            } catch (RuntimeException e) {
                log.error("payout statements of tenant {} failed and will be built on the next run ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: tenant id and exception class
            }
        }
    }
}
