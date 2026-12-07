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
 * PHL-022-D5: daily, deletes controlled-register entries past their 3-year retention (see {@link ControlledRegisterService#purgeExpired}).
 * Off by default (app.pharmacy.register-retention-enabled): deleting a statutory record is irreversible and whether the clinic must
 * archive it first is a pending decision (DECISIONS_PENDING, PHL-022 retention).
 */
@Component
public class ControlledRegisterRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(ControlledRegisterRetentionJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ControlledRegisterService service;
    private final boolean enabled;

    ControlledRegisterRetentionJob(JdbcTemplate jdbc, TenantScope tenantScope, ControlledRegisterService service,
                                   @org.springframework.beans.factory.annotation.Value("${app.pharmacy.register-retention-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${app.pharmacy.register-retention-cron:0 30 3 * * *}")
    @SchedulerLock(name = "pharmacy-register-retention", lockAtMostFor = "PT30M")
    public void scheduled() {
        if (enabled) {
            runOnce();
        }
    }

    /** One pass over all tenants; a failing tenant does not stop the others. Returns the entries deleted. */
    public int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                Integer k = tenantScope.run(tenantId, service::purgeExpired);
                n += k == null ? 0 : k;
            } catch (RuntimeException e) {
                log.warn("register retention failed for tenant {}; the next run retries", tenantId, e);
            }
        }
        return n;
    }
}
