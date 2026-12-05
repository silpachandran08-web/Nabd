package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CLN-034: the CSO's cross-tenant view of Rx-alert behaviour and the what-if for a tier change (activation stays the CLN-033
 * endpoint). Platform token with kb_import:edit (the CSO permission of the CLN-033 switch; a dedicated one is a pending decision).
 * Sums per rule from the rollups through definer functions: never a clinic's own row, no patient data.
 */
@RestController
public class CsoAlertAnalyticsController {

    /** A rule is a tuning candidate above this override rate over at least MIN_ALERTS alerts (the story's thresholds). */
    static final double CANDIDATE_OVERRIDE_RATE = 0.9;
    static final long CANDIDATE_MIN_ALERTS = 100;
    static final int SIMULATION_DAYS = 30;
    private static final Set<String> KINDS = Set.of("allergy", "pregnancy", "controlled", "ddi", "duplicate");
    private static final Set<String> SEVERITIES = Set.of("mild", "moderate", "severe", "caution", "contraindicated", "major", "minor");
    private static final Set<String> TIERS = Set.of("interruptive", "required_decision", "advisory");
    private static final Pattern ISO_WEEK = Pattern.compile("^(\\d{4})-W(\\d{2})$");

    @Schema(name = "CsoAlertRule")
    public record RuleRow(String ruleId, String kind, String severity, String tier, long shown, double overrideRate, double removedRate,
                          long tenants, Map<String, Long> reasons, boolean tuningCandidate, boolean relaxable) {
    }

    @Schema(name = "CsoAlertAnalytics")
    public record Analytics(String weekStart, String weekEnd, List<RuleRow> rules) {
    }

    @Schema(name = "AlertTierChange")
    public record Change(@NotBlank @Size(max = 20) String kind, @NotBlank @Size(max = 20) String severity, @NotBlank @Size(max = 20) String tier) {
    }

    @Schema(name = "AlertTierSimulateRequest")
    public record SimulateRequest(@NotEmpty @Size(max = 50) List<@Valid Change> changes) {
    }

    @Schema(name = "AlertTierSimulation")
    public record Simulation(String from, String to, double interruptivePer20Rx, double overrideRate,
                             double currentInterruptivePer20Rx, double currentOverrideRate) {
    }

    private final AlertAnalyticsRepository repo;
    private final ClinicClock clock;

    CsoAlertAnalyticsController(AlertAnalyticsRepository repo, ClinicClock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    /** week = ISO week (2026-W49) or any date in it; default is the last complete week. */
    @GetMapping("/internal/v1/cds/alert-analytics")
    @PreAuthorize("hasAuthority('kb_import:edit')")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Analytics analytics(@RequestParam(required = false) String week) {
        LocalDate monday = weekStart(week, clock.today(ClinicClock.UTC));
        LocalDate sunday = monday.plusDays(6);
        List<RuleRow> rules = repo.csoRules(monday, sunday).stream().map(r -> {
            double override = ClinicalAlertReportController.rate(r.overridden(), r.shown());
            return new RuleRow(r.ruleId(), r.kind(), r.severity(), r.tier(), r.shown(), override,
                    ClinicalAlertReportController.rate(r.removed(), r.shown()), r.tenants(), r.reasons(),
                    r.overridden() * 100 > 90 * r.shown() && r.shown() >= CANDIDATE_MIN_ALERTS,
                    "advisory".equals(repo.floor(r.kind(), r.severity())));
        }).toList();
        return new Analytics(monday.toString(), sunday.toString(), rules);
    }

    /** What the last 30 clinic days would have looked like under the proposed tiers. Nothing is stored or changed. */
    @PostMapping("/internal/v1/cds/alert-tiers/simulate")
    @PreAuthorize("hasAuthority('kb_import:edit')")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Simulation simulate(@Valid @RequestBody SimulateRequest req) {
        Map<String, String> changes = new HashMap<>();
        for (Change c : req.changes()) {
            if (!KINDS.contains(c.kind()) || !SEVERITIES.contains(c.severity()) || !TIERS.contains(c.tier())
                    || changes.put(c.kind() + ":" + c.severity(), c.tier()) != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "TIERS_INVALID", "Tiers invalid",
                        "Send a known kind, severity and tier, once per kind and severity.");
            }
            if ("advisory".equals(c.tier()) && !"advisory".equals(repo.floor(c.kind(), c.severity()))) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TIER_BELOW_FLOOR", "Tier below the safety floor",
                        "A warning that needs a recorded decision today cannot be made advisory.");
            }
        }
        LocalDate to = clock.today(ClinicClock.UTC).minusDays(1);
        LocalDate from = to.minusDays(SIMULATION_DAYS - 1);
        List<AlertAnalyticsRepository.Base> base = repo.csoBase(from, to);
        long rx = repo.csoRx(from, to);
        AlertTierSimulation.Result now = AlertTierSimulation.project(base, Map.of(), rx);
        AlertTierSimulation.Result projected = AlertTierSimulation.project(base, changes, rx);
        return new Simulation(from.toString(), to.toString(), projected.interruptivePer20Rx(), projected.overrideRate(),
                now.interruptivePer20Rx(), now.overrideRate());
    }

    static LocalDate weekStart(String week, LocalDate today) {
        if (week == null || week.isBlank()) {
            return today.minusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        }
        try {
            Matcher m = ISO_WEEK.matcher(week.trim());
            LocalDate d = m.matches()
                    ? LocalDate.of(Integer.parseInt(m.group(1)), 1, 4).with(IsoFields.WEEK_OF_WEEK_BASED_YEAR, Integer.parseInt(m.group(2)))
                    : LocalDate.parse(week.trim());
            return d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        } catch (RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-week", "Invalid week", "week is an ISO week (2026-W49) or a date.");
        }
    }
}
