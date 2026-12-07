package com.nabd.hms.pharmacy;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * PHL-024: nightly, compares each controlled-drug register balance (NDPS, SFDA, MOHAP/DHA, MOPH) with the batch on hand and flags every difference
 * (see {@link ControlledRegisterService#reconcile}). It only reads and flags: nothing is adjusted.
 */
@Component
public class ControlledRegisterReconcileJob {

    private static final Logger log = LoggerFactory.getLogger(ControlledRegisterReconcileJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ControlledRegisterService service;

    ControlledRegisterReconcileJob(JdbcTemplate jdbc, TenantScope tenantScope, ControlledRegisterService service) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
    }

    @Scheduled(cron = "${app.pharmacy.register-reconcile-cron:0 15 2 * * *}")
    @SchedulerLock(name = "pharmacy-register-reconcile", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce();
    }

    /** One pass over all tenants; a failing tenant does not stop the others (the next run retries it). Returns the flags raised. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::reconcile);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("register reconciliation failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
