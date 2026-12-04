package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.InternalCaller;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ACC-047: the Edge's read of a clinic's published booking page by its public slug: branding and the shown doctors only, never another clinic's. */
@RestController
class InternalBrandedSiteController {

    @Schema(name = "InternalBrandedSite")
    record Site(UUID tenantId, String clinicName, String timeZone, String logoUrl, Map<String, String> theme, String introText, List<String> languages,
                List<String> allowedEmbedOrigins, List<BrandedSiteService.Doctor> doctors) {
    }

    private final BrandedSiteService service;
    private final TenantScope tenantScope;
    private final JdbcTemplate jdbc;
    private final com.nabd.hms.common.ClinicClock clock;

    InternalBrandedSiteController(BrandedSiteService service, TenantScope tenantScope, JdbcTemplate jdbc, com.nabd.hms.common.ClinicClock clock) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/internal/v1/sites/{slug}")
    Site site(@PathVariable String slug) {
        var caller = InternalCaller.current();
        // Unknown, unpublished and "this service may not act for that clinic" are all the same 404 (no slug enumeration).
        UUID tid = service.tenantOfSlug(slug).filter(caller::mayAct).orElseThrow(() -> ApiException.notFound("No such page."));
        return tenantScope.run(tid, () -> {
            var s = service.read(tid).filter(BrandedSiteService.Site::published).orElseThrow(() -> ApiException.notFound("No such page."));
            var shown = service.bookableDoctors(tid).stream().filter(d -> s.doctorsShown().contains(d.doctorId())).toList();
            return new Site(tid, jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tid), clock.zone(tid).getId(), s.logoUrl(), s.theme(),
                    s.introText(), s.languages(), s.allowedEmbedOrigins(), shown);
        });
    }
}
