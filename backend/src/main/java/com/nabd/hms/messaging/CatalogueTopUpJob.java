package com.nabd.hms.messaging;

import com.nabd.hms.common.TenantScope;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.UUID;

/**
 * FEF-041: clinics that instantiated their starter templates earlier get the rows the catalogue gained since (new keys, a language
 * filled in), queued for Meta like any other catalogue row. Once a day; a clinic that has no starter set is skipped (it still gets
 * the whole set on instantiation). One clinic failing never stops the others.
 */
@Component
public class CatalogueTopUpJob {

    private static final Logger log = LoggerFactory.getLogger(CatalogueTopUpJob.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final TemplateCatalogueRepository repo;

    CatalogueTopUpJob(JdbcTemplate jdbc, TenantScope tenantScope, TemplateCatalogueRepository repo) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.repo = repo;
    }

    @Scheduled(fixedDelayString = "${app.templates.catalogue-topup-ms:86400000}", initialDelayString = "${app.templates.catalogue-topup-ms:86400000}")
    @SchedulerLock(name = "catalogue-template-topup", lockAtMostFor = "PT30M")
    public void scheduled() {
        runOnce();
    }

    /** @return template rows added across all clinics. */
    public int runOnce() {
        int added = 0;
        for (var t : jdbc.queryForList("SELECT id, slug FROM tenants")) {
            UUID id = (UUID) t.get("id");
            String slug = String.valueOf(t.get("slug")).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
            try {
                added += tenantScope.run(id, () -> repo.topUp(id, slug));
            } catch (RuntimeException e) {
                log.warn("catalogue top-up failed for tenant {} ({})", id, e.getClass().getSimpleName());
            }
        }
        return added;
    }
}
