package com.nabd.hms.organization.export;

import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * ADM-015: the export worker. Each pass looks at every clinic in its own tenant scope (no RLS bypass), claims at most one started
 * export per clinic, writes one dataset per transaction (the drawer polls the progress), then stores the archive and sends the
 * links: WhatsApp inside the last transaction (outbox), email after it commits. A failure marks the job failed with a generic
 * message (no row data in logs) so the owner can start again. Jobs left half-done by a crashed instance are failed after 2 hours.
 */
@Component
public class DataExportJob {

    private static final Logger log = LoggerFactory.getLogger(DataExportJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final DataExportService service;
    private final EmailSender email;

    DataExportJob(JdbcTemplate jdbc, TenantScope tenantScope, DataExportService service, EmailSender email) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.service = service;
        this.email = email;
    }

    @Scheduled(fixedDelayString = "${app.data-export.interval-ms:30000}", initialDelayString = "${app.data-export.interval-ms:30000}")
    @SchedulerLock(name = "data-export", lockAtMostFor = "PT2H")
    public void scheduled() {
        runOnce();
    }

    /** One pass; returns the exports completed. */
    public int runOnce() {
        int done = 0;
        for (UUID tenant : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            tenantScope.run(tenant, () -> jdbc.update("UPDATE data_export_jobs SET status = 'failed', error_message = 'The export was interrupted. Start it again.' "
                    + "WHERE tenant_id = ? AND status = 'running' AND started_at < now() - interval '2 hours'", tenant));
            DataExportService.Claimed job = tenantScope.run(tenant, service::claimNext);
            if (job != null && process(tenant, job)) {
                done++;
            }
        }
        return done;
    }

    private boolean process(UUID tenant, DataExportService.Claimed job) {
        DataExportService.Ready ready;
        Path archive = null;
        try {
            archive = Files.createTempFile("nabd-export-", ".zip");
            // the clinics to read: this one, or the branches the owner listed (each read in its own tenant scope, no RLS bypass)
            List<UUID> scopes = job.branchIds().isEmpty() ? List.of(tenant) : job.branchIds();
            Map<UUID, Map<String, Map<String, Long>>> counts = new LinkedHashMap<>();
            scopes.forEach(b -> counts.put(b, new LinkedHashMap<>()));
            Map<String, Object> manifest;
            int files;
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(archive), 1 << 16)) {
                ExportArchive zip = new ExportArchive(file);
                if (!job.branchIds().isEmpty()) {
                    for (UUID b : scopes) {
                        if (!b.equals(tenant)) {
                            tenantScope.run(b, () -> service.auditBranchRead(job, tenant));
                        }
                    }
                }
                for (String dataset : job.datasets()) {
                    long rows = 0;
                    for (UUID b : scopes) {
                        String prefix = job.branchIds().isEmpty() ? "" : "branches/" + b + "/";
                        rows += tenantScope.run(b, () -> service.writeDataset(job, prefix, dataset, zip, counts.get(b)));
                    }
                    long total = rows;
                    tenantScope.run(tenant, () -> service.progress(job.id(), dataset, total));
                }
                manifest = service.sealArchive(job, zip, counts, tenant);
                files = zip.entries().size() + 1; // + manifest.json
            }
            String sha = ExportArchive.sha256(archive);
            long bytes = Files.size(archive);
            String key = service.store(tenant, job.id(), archive);
            ready = tenantScope.run(tenant, () -> service.finish(job, manifest, sha, bytes, files, key));
        } catch (IOException | RuntimeException e) {
            log.warn("export {} failed for tenant {} ({})", job.id(), tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            tenantScope.run(tenant, () -> service.fail(job.id()));
            return false;
        } finally {
            if (archive != null) {
                try {
                    Files.deleteIfExists(archive);
                } catch (IOException ignored) {
                    // temp file in the OS temp dir
                }
            }
        }
        if (ready.email() != null && !ready.email().isBlank()) {
            try { // the body names the clinic's export and the link only: no patient data
                email.send(ready.email(), "Your Nabd data export is ready",
                        "Your clinic data export is ready. Open this link and confirm with the code sent to your mobile. It works for 72 hours and 3 downloads:\n\n"
                                + service.downloadUrl(ready.token()));
            } catch (RuntimeException e) {
                log.warn("export {} email not sent ({})", job.id(), e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return true;
    }
}
