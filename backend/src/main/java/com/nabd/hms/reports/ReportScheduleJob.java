package com.nabd.hms.reports;

import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * ADM-051: the scheduled-report worker. Each pass runs every due schedule (one transaction each, per clinic, no RLS bypass), then
 * sends due emails after their transaction commits: the body carries the link only, never the report. WhatsApp deliveries go
 * through the notification outbox, which owns their retries; each pass reads their outcome back (sent, or failed and alerted). Logs
 * carry ids only.
 */
@Component
public class ReportScheduleJob {

    private static final Logger log = LoggerFactory.getLogger(ReportScheduleJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final ReportScheduleService service;
    private final EmailSender email;

    ReportScheduleJob(JdbcTemplate jdbc, TenantScope tenantScope, ReportScheduleService service, EmailSender email) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.email = email;
    }

    @Scheduled(fixedDelayString = "${app.report-schedules.interval-ms:60000}", initialDelayString = "${app.report-schedules.interval-ms:60000}")
    @SchedulerLock(name = "report-schedules", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce(email);
    }

    /** One pass with the given sender (tests pass a failing one); returns the schedules run. */
    public int runOnce(EmailSender sender) {
        int runs = 0;
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            for (UUID id : tenantScope.run(tenant, service::dueIds)) {
                try {
                    if (Boolean.TRUE.equals(tenantScope.run(tenant, () -> service.runOne(id)))) runs++;
                } catch (RuntimeException e) {
                    log.warn("report schedule {} run failed for tenant {} ({})", id, tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
                    tenantScope.run(tenant, () -> service.runFailed(id));
                }
            }
            List<ReportScheduleService.EmailDue> due = tenantScope.run(tenant, service::claimEmails);
            for (ReportScheduleService.EmailDue d : due) {
                boolean sent;
                try {
                    sender.send(d.email(), "Your scheduled clinic report",
                            "A scheduled report from your clinic is ready. Open this link and confirm with the code we email you. "
                                    + "It works for 7 days and 3 downloads:\n\n" + d.url());
                    sent = true;
                } catch (RuntimeException e) {
                    log.warn("report delivery {} email failed ({})", d.deliveryId(), e.getClass().getSimpleName()); // log-phi-ok: exception class name
                    sent = false;
                }
                boolean ok = sent;
                tenantScope.run(tenant, () -> service.emailOutcome(d.deliveryId(), ok));
            }
            tenantScope.run(tenant, service::whatsAppOutcomes);
        }
        return runs;
    }
}
