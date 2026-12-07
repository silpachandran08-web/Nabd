package com.nabd.hms.packages;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** COM-045: marks WhatsApp package orders whose payment link ran out (24 h) as expired. Nothing was created for them, so this only tidies the record. */
@Component
class PackageOrderExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(PackageOrderExpiryJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final PackageOrderService orders;

    PackageOrderExpiryJob(JdbcTemplate jdbc, TenantScope tenantScope, PackageOrderService orders) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.orders = orders;
    }

    @Scheduled(fixedDelayString = "${app.packages.order-expiry-ms:900000}", initialDelayString = "${app.packages.order-expiry-ms:900000}")
    @SchedulerLock(name = "package-order-expiry", lockAtMostFor = "PT10M")
    void scheduled() {
        runOnce();
    }

    int runOnce() {
        int n = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            try {
                n += tenantScope.run(tenantId, orders::expireDue);
            } catch (RuntimeException e) {
                log.warn("package order expiry failed for tenant {}", tenantId, e);
            }
        }
        return n;
    }
}
