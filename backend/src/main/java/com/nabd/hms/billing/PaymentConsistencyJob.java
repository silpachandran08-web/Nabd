package com.nabd.hms.billing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** FIN-001: nightly check that invoices.paid equals SUM(invoice_payments.amount) for every tenant. A mismatch raises a real alert:
 * an audit event plus a message to each clinic owner (once per clinic day), besides the ERROR log line "ALERT payment-consistency".
 * shortcut: the "metric" is a log line (no metrics library in the app yet); wire it to the monitoring stack when one exists.
 * Runs on every instance (no scheduler lock); the check is read-only so a double run is harmless. */
@Component
public class PaymentConsistencyJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentConsistencyJob.class);

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final PaymentConsistencyJob self;
    private final ActorDirectory actors;
    private final NotificationPort notifications;
    private final AuditService audit;
    private final ClinicClock clock;

    PaymentConsistencyJob(JdbcTemplate jdbc, TenantContext tenantContext, @org.springframework.context.annotation.Lazy PaymentConsistencyJob self,
                          ActorDirectory actors, NotificationPort notifications, AuditService audit, ClinicClock clock) {
        this.actors = actors;
        this.notifications = notifications;
        this.audit = audit;
        this.clock = clock;
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.self = self;
    }

    @Scheduled(cron = "${app.billing.consistency-cron:0 30 2 * * *}")
    @SchedulerLock(name = "payment-consistency", lockAtMostFor = "PT1H")
    public void runAll() {
        List<UUID> tenants = jdbc.query("SELECT id FROM tenants", (rs, i) -> UUID.fromString(rs.getString("id")));
        for (UUID tenantId : tenants) {
            try {
                self.check(tenantId);
            } catch (RuntimeException e) {
                log.error("ALERT payment-consistency check failed for tenant {}", tenantId, e);
            }
        }
    }

    /** Returns the number of invoices of this tenant whose paid differs from the sum of their payments. */
    @Transactional // writes the alert; the check itself only reads
    public int check(UUID tenantId) {
        tenantContext.set(tenantId);
        Integer mismatches = jdbc.queryForObject(
                "SELECT count(*) FROM invoices i WHERE i.tenant_id = ? AND i.paid <> " +
                        "(SELECT COALESCE(SUM(p.amount), 0) FROM invoice_payments p WHERE p.tenant_id = i.tenant_id AND p.invoice_id = i.id)",
                Integer.class, tenantId);
        int n = mismatches == null ? 0 : mismatches;
        log.info("metric billing.payment_consistency.mismatches tenant={} value={}", tenantId, n);
        if (n > 0) {
            log.error("ALERT payment-consistency tenant={} mismatches={}", tenantId, n);
            raiseAlert(tenantId, n);
        }
        return n;
    }

    private void raiseAlert(UUID tenantId, int n) {
        var day = clock.clinicDate(tenantId);
        audit.record(tenantId, "system", null, "Payment consistency check", "System", null, "billing.payment_mismatch_detected", "tenant", tenantId, null,
                java.util.Map.of("mismatches", n, "day", day.toString()));
        if (!notifications.sendable(NotificationPurpose.PAYMENT_MISMATCH_ALERT, "en")) {
            return; // no approved template yet: the audit event and the log line still stand (a failed request would roll the audit back)
        }
        for (ActorDirectory.OwnerContact o : actors.activeOwners(tenantId)) {
            if (o.mobilePhone() == null || o.mobilePhone().isBlank()) {
                continue;
            }
            try {
                notifications.request(new NotificationRequest(NotificationPurpose.PAYMENT_MISMATCH_ALERT, "payment_mismatch", tenantId, null, o.mobilePhone(), "en",
                        List.of(String.valueOf(n)), null, null, null, "payment-mismatch:" + day + ":" + tenantId + ":" + o.id()));
            } catch (ApiException e) { // no approved template yet; the audit event and the log line still stand
                log.info("payment mismatch message for tenant {} not sent: {}", tenantId, e.getMessage());
            }
        }
    }
}
