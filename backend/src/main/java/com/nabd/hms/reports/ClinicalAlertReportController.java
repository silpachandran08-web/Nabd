package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** CLN-034: the clinic's own Rx-alert analytics (owner reports). Read from the nightly rollups, one tenant (RLS), rule ids and
 * reason codes only, no patient data. */
@RestController
@RequestMapping("/v1/reports/clinical-alerts")
public class ClinicalAlertReportController {

    static final int MAX_DAYS = 93;

    @Schema(name = "ClinicalAlertRow")
    public record Row(String key, long shown, double overrideRate, double removedRate, Map<String, Long> reasons) {
    }

    @Schema(name = "ClinicalAlertsResponse")
    public record Response(List<Row> rows, double interruptivePer20Rx) {
    }

    private final AlertAnalyticsRepository repo;
    private final TenantContext tenantContext;
    private final ClinicClock clock;

    ClinicalAlertReportController(AlertAnalyticsRepository repo, TenantContext tenantContext, ClinicClock clock) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.clock = clock;
    }

    /** from/to are clinic days, inclusive; default is the 7 days ending yesterday. groupBy: rule (default) or kind. */
    @GetMapping
    @PreAuthorize("hasAuthority('reports:view')")
    @Transactional(readOnly = true)
    public Response get(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                        @RequestParam(defaultValue = "rule") String groupBy) {
        if (!"rule".equals(groupBy) && !"kind".equals(groupBy)) {
            // shortcut: no per-doctor dimension in the rollup (spec pk is tenant, day, rule); add it with a doctor column when asked
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-group-by", "Invalid groupBy", "groupBy is rule or kind.");
        }
        UUID tenantId = tenantContext.current();
        LocalDate end = to != null ? to : clock.clinicDate(tenantId).minusDays(1);
        LocalDate start = from != null ? from : end.minusDays(6);
        if (start.isAfter(end) || start.plusDays(MAX_DAYS).isBefore(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-range", "Invalid date range",
                    "from must not be after to, and the range is at most " + MAX_DAYS + " days.");
        }
        long rx = repo.tenantRx(tenantId, start, end);
        double per20 = rx == 0 ? 0 : Math.round(repo.tenantInterruptive(tenantId, start, end) * 20.0 / rx * 10000) / 10000.0;
        return new Response(repo.tenantRules(tenantId, start, end, "kind".equals(groupBy)).stream()
                .map(r -> new Row(r.ruleId(), r.shown(), rate(r.overridden(), r.shown()), rate(r.removed(), r.shown()), r.reasons())).toList(), per20);
    }

    static double rate(long n, long of) {
        return of == 0 ? 0 : Math.round((double) n / of * 10000) / 10000.0;
    }
}
