package com.nabd.hms.reports;

import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.reports.dto.MoneyResponse;
import com.nabd.hms.reports.dto.RevenueResponse;
import com.nabd.hms.reports.dto.OverviewResponse;
import com.nabd.hms.reports.dto.PackagesReportResponse;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.reports.dto.BillingLeakageResponse;
import com.nabd.hms.reports.dto.DailyMoneyResponse;
import com.nabd.hms.reports.dto.DoctorPunctualityResponse;
import com.nabd.hms.reports.dto.NoShowRiskResponse;
import com.nabd.hms.reports.dto.RetentionResponse;
import com.nabd.hms.reports.dto.SourceBreakdownResponse;
import com.nabd.hms.reports.dto.StaffPerformanceReport;
import com.nabd.hms.reports.dto.StaffPerformanceResponse;
import com.nabd.hms.staff.StaffService;
import com.nabd.hms.staff.dto.CallerInfo;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.nabd.hms.reports.ReportsModels.DoctorPunctualityRow;
import static com.nabd.hms.reports.ReportsModels.LeakageRow;
import static com.nabd.hms.reports.ReportsModels.NoShowRiskRow;
import static com.nabd.hms.reports.ReportsModels.StaffCollectionRow;

/**
 * E20 Owner Insights, scoped to live queries over the operational tables rather than NB-228's
 * separate nightly-aggregated read model (needs NB-007's event bus/outbox, doesn't exist). At this
 * app's data volume a live query is fast; the read-model migration is a straightforward follow-up
 * once NB-228's dependencies land, not a rewrite of these queries.
 */
@Service
public class ReportsService {

    private static final int MAX_RANGE_DAYS = 365;
    private static final int NO_SHOW_RISK_THRESHOLD = 2;
    private static final int NO_SHOW_LOOKBACK_DAYS = 90;
    private static final String NO_SHOW_RULE =
            NO_SHOW_RISK_THRESHOLD + "+ no-shows in the last " + NO_SHOW_LOOKBACK_DAYS + " days";
    private static final int LEAKAGE_LOOKBACK_DAYS = 90;
    private static final int PUNCTUALITY_LOOKBACK_DAYS = 90;
    private static final String PUNCTUALITY_ACCESS_NOTE =
            "Owner-only aggregate. No per-patient log; not visible to Doctor or Reception roles.";

    private final ReportsRepository repo;
    private final StaffService staffService;
    private final AuditService auditService;
    private final TenantContext tenantContext;

    private final ClinicClock clock;

    private final ActorDirectory actors;
    private final com.nabd.hms.organization.api.RegionRules regions;

    ReportsService(ReportsRepository repo, StaffService staffService, AuditService auditService, TenantContext tenantContext, ClinicClock clock, ActorDirectory actors,
                    com.nabd.hms.organization.api.RegionRules regions) {
        this.regions = regions;
        this.actors = actors;
        this.clock = clock;
        this.repo = repo;
        this.staffService = staffService;
        this.auditService = auditService;
        this.tenantContext = tenantContext;
    }

    /** Owner home — one call for the whole "Today at a glance" page, all on the clinic's own day. */
    @Transactional(readOnly = true)
    public OverviewResponse overview(UUID tenantId, LocalDate from, LocalDate to) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId);
        LocalDate today = clock.today(zone);
        Instant dayStart = today.atStartOfDay(zone).toInstant();
        Instant dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant();
        int checkoutPending = repo.checkoutPendingOn(tenantId, today);
        OverviewResponse.RangeTotals range = from == null && to == null ? null : rangeTotals(tenantId, zone, today, from, to);
        return new OverviewResponse(
                today,
                repo.visitsOn(tenantId, today),
                new OverviewResponse.Collections(repo.collectedOn(tenantId, dayStart, dayEnd), repo.invoiceCountOn(tenantId, dayStart, dayEnd),
                        repo.unpaidInvoiceCountOn(tenantId, dayStart, dayEnd)),
                new OverviewResponse.Checkout(checkoutPending, repo.outstandingTotal(tenantId)),
                new OverviewResponse.Packages(repo.packagesSoldOn(tenantId, dayStart, dayEnd), repo.sessionsOwed(tenantId)),
                repo.paymentSplitOn(tenantId, dayStart, dayEnd),
                new OverviewResponse.DayClose(repo.unbilledConsultationsOn(tenantId, today), checkoutPending, repo.dayClosed(tenantId, today)),
                repo.activeStaffSince(tenantId, dayStart, today),
                repo.staffSummary(tenantId), range);
    }

    /** OPS-010: closed past days come from the rollups, today (when in range) from a live delta bounded to today. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private OverviewResponse.RangeTotals rangeTotals(UUID tenantId, ZoneId zone, LocalDate today, LocalDate from, LocalDate to) {
        if (from != null && to != null && from.plusDays(MAX_RANGE_DAYS).isBefore(to)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "range-too-large", "Range too large", "Pick at most " + (MAX_RANGE_DAYS + 1) + " days.");
        }
        Range r = range(tenantId, 0, from, to);
        LocalDate lastClosed = r.to().isBefore(today) ? r.to() : today.minusDays(1);
        OverviewResponse.RangeTotals t = repo.rollupTotals(tenantId, r.from(), lastClosed);
        if (r.to().isBefore(today)) {
            return new OverviewResponse.RangeTotals(r.from(), r.to(), t.visits(), t.completed(), t.noShows(), t.billed(), t.collected(), t.byMethod(), t.packagesSold(), t.asOf());
        }
        Instant start = today.atStartOfDay(zone).toInstant();
        Instant end = today.plusDays(1).atStartOfDay(zone).toInstant();
        var v = repo.visitsOn(tenantId, today);
        var byMethod = new java.util.TreeMap<>(t.byMethod());
        repo.paymentSplitOn(tenantId, start, end).forEach(p -> byMethod.merge(p.method(), p.amount(), BigDecimal::add));
        return new OverviewResponse.RangeTotals(r.from(), r.to(), t.visits() + v.total(), t.completed() + v.completed(),
                t.noShows() + repo.bookingsAndNoShows(tenantId, start, end, clock.now())[1], t.billed().add(repo.billedOn(tenantId, start, end)),
                t.collected().add(repo.collectedOn(tenantId, start, end)), byMethod, t.packagesSold() + repo.packagesSoldOn(tenantId, start, end), clock.now());
    }

    @Transactional(readOnly = true)
    public DailyMoneyResponse dailyMoney(UUID tenantId) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId); // report days are the clinic's days
        LocalDate today = clock.today(zone);
        Instant dayStart = today.atStartOfDay(zone).toInstant();
        Instant dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant();
        return new DailyMoneyResponse(repo.billedOn(tenantId, dayStart, dayEnd), repo.collectedOn(tenantId, dayStart, dayEnd),
                repo.outstandingTotal(tenantId), repo.invoiceCountOn(tenantId, dayStart, dayEnd), repo.paymentCountOn(tenantId, dayStart, dayEnd));
    }

    /** A report period in clinic days: explicit from/to (inclusive), or the last `days` days up to today. */
    public record Range(LocalDate from, LocalDate to) {
    }

    @Transactional(readOnly = true)
    public Range range(UUID tenantId, Integer days, LocalDate from, LocalDate to) {
        LocalDate today = clock.today(tenantId);
        if (from == null && to == null) {
            return new Range(today.minusDays(days == null ? 30 : days), today);
        }
        LocalDate f = from != null ? from : to;
        LocalDate t = to != null ? to : from;
        if (t.isBefore(f) || f.plusDays(366).isBefore(t)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-period", "Invalid period",
                    "Pick a start date on or before the end date, at most a year apart.");
        }
        return new Range(f, t);
    }

    /** Reports → Today's money for a period of clinic days (inclusive). */
    @Transactional(readOnly = true)
    public MoneyResponse money(UUID tenantId, Range r) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId);
        LocalDate today = clock.today(zone);
        Instant start = r.from().atStartOfDay(zone).toInstant();
        Instant end = r.to().plusDays(1).atStartOfDay(zone).toInstant();
        boolean includesToday = !today.isBefore(r.from()) && !today.isAfter(r.to());
        var region = regions.region(repo.region(tenantId).orElse("IN"));
        int[] bookings = repo.bookingsAndNoShows(tenantId, start, end, clock.now());
        return new MoneyResponse(r.from(), r.to(), includesToday, region.currency(), region.taxRegime(),
                repo.collectedOn(tenantId, start, end), repo.invoiceCountOn(tenantId, start, end),
                repo.taxBilledBetween(tenantId, start, end), bookings[1], bookings[0],
                includesToday ? repo.waitingNow(tenantId, today) : null,
                repo.tenderBetween(tenantId, start, end), repo.topServicesBetween(tenantId, start, end, 5), null);
    }

    /** ADM-048 Revenue by service, doctor or payer type for a period of clinic days (inclusive). */
    @Transactional(readOnly = true)
    public RevenueResponse revenue(UUID tenantId, Range r, String groupBy) {
        if (!java.util.Set.of("service", "doctor", "payer").contains(groupBy)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-group-by", "Invalid groupBy", "groupBy must be service, doctor or payer.");
        }
        ZoneId zone = clock.zone(tenantId);
        Instant start = r.from().atStartOfDay(zone).toInstant();
        Instant end = r.to().plusDays(1).atStartOfDay(zone).toInstant();
        var region = regions.region(repo.region(tenantId).orElse("IN"));
        var mix = repo.revenueByPayerType(tenantId, start, end);
        var rows = switch (groupBy) {
            case "service" -> repo.revenueByService(tenantId, start, end);
            case "doctor" -> repo.revenueByDoctor(tenantId, start, end);
            default -> mix;
        };
        return new RevenueResponse(r.from(), r.to(), groupBy, region.currency(), repo.revenueTotalMinor(tenantId, start, end), rows, mix,
                mix.stream().anyMatch(m -> m.key().equals("insurer")), List.of());
    }

    /** OWN-026 Reports → Packages for a period of clinic days (inclusive). No revenue recognition split. */
    @Transactional(readOnly = true)
    public PackagesReportResponse packages(UUID tenantId, Range r) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId);
        Instant start = r.from().atStartOfDay(zone).toInstant();
        Instant end = r.to().plusDays(1).atStartOfDay(zone).toInstant();
        return new PackagesReportResponse(r.from(), r.to(), repo.packageSalesByDay(tenantId, r.from(), r.to(), zone),
                repo.packageRedemption(tenantId, start, end),
                repo.expiredPackagesWithValue(tenantId, r.from(), r.to(), clock.today(zone)));
    }

    @Transactional(readOnly = true)
    public List<SourceBreakdownResponse> sourceBreakdown(UUID tenantId, Range r) {
        tenantContext.set(tenantId);
        long untagged = repo.untaggedVisits(tenantId, r.from(), r.to());
        ZoneId zone = clock.zone(tenantId);
        java.util.Map<String, Long> bookings = new java.util.HashMap<>(repo.campaignBookings(tenantId,
                r.from().atStartOfDay(zone).toInstant(), r.to().plusDays(1).atStartOfDay(zone).toInstant()));
        List<SourceBreakdownResponse> rows = new java.util.ArrayList<>();
        for (var s : repo.sourceBreakdown(tenantId, r.from(), r.to())) {
            Long b = s.sourceTag() == null ? null : bookings.remove(s.sourceTag());
            rows.add(new SourceBreakdownResponse(s.source(), s.sourceTag(), s.visitCount(), s.revenue(), untagged, s.sourceTag() == null ? null : b == null ? 0L : b));
        }
        // a tag with bookings but nobody attended yet still shows, with zero visits
        bookings.forEach((tag, n) -> rows.add(new SourceBreakdownResponse("campaign", tag, 0, java.math.BigDecimal.ZERO, untagged, n)));
        return rows;
    }

    /** NB-231: same row-scoping convention as NB-051 — "own_patients_only" staff see only their own row. */
    @Transactional(readOnly = true)
    public List<StaffPerformanceResponse> staffPerformance(UUID tenantId, UUID callerStaffId, Range r) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId); // report days are the clinic's days
        CallerInfo caller = staffService.getCallerInfo(tenantId, callerStaffId);
        UUID scopedToStaffId = ownRowOnly(caller) ? callerStaffId : null;
        Instant since = r.from().atStartOfDay(zone).toInstant();
        Instant until = r.to().plusDays(1).atStartOfDay(zone).toInstant();
        return repo.staffCollection(tenantId, r.from(), r.to(), since, until, scopedToStaffId).stream()
                .map(s -> new StaffPerformanceResponse(s.staffId(), s.staffName(), s.collected(), s.paymentCount(),
                        s.handledCount(), s.discountCount(), s.overrideCount())).toList();
    }

    /** NB-231: the access rule stated on the surface, same convention as NB-235's echoed rule text. */
    @Transactional(readOnly = true)
    public StaffPerformanceReport staffPerformanceReport(UUID tenantId, UUID callerStaffId, Range r) {
        tenantContext.set(tenantId);
        CallerInfo caller = staffService.getCallerInfo(tenantId, callerStaffId);
        String scopeNote = ownRowOnly(caller)
                ? "You can see only your own row."
                : "You can see every staff member's row (full access).";
        return new StaffPerformanceReport(scopeNote, staffPerformance(tenantId, callerStaffId, r));
    }

    /** ADM-047: every row only for a caller who manages staff and is not scoped to their own patients (a receptionist with reports:view sees their own). */
    private static boolean ownRowOnly(CallerInfo caller) {
        return !ReportLibraryService.teamView(caller.scope(), ReportLibraryService.has("staff:view"));
    }

    @Transactional(readOnly = true)
    public RetentionResponse retention(UUID tenantId) {
        tenantContext.set(tenantId);
        int totalPatients = repo.totalActivePatients(tenantId);
        int repeatPatients = repo.repeatPatientCount(tenantId);
        int visitedPatients = repo.patientsWithAtLeastOneVisit(tenantId);
        int completedVisits = repo.completedVisitCount(tenantId);
        double repeatRate = visitedPatients == 0 ? 0.0 : (100.0 * repeatPatients / visitedPatients);
        double avgVisits = visitedPatients == 0 ? 0.0 : ((double) completedVisits / visitedPatients);
        return new RetentionResponse(totalPatients, repeatPatients, round1(repeatRate), round1(avgVisits));
    }

    @Transactional(readOnly = true)
    public NoShowRiskResponse noShowRisk(UUID tenantId) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId); // report days are the clinic's days
        LocalDate today = clock.today(zone);
        LocalDate since = today.minusDays(NO_SHOW_LOOKBACK_DAYS);
        List<NoShowRiskRow> rows = repo.noShowRiskToday(tenantId, today, since, NO_SHOW_RISK_THRESHOLD);
        return new NoShowRiskResponse(NO_SHOW_RULE, rows.stream()
                .map(r -> new NoShowRiskResponse.Entry(r.patientId(), r.patientName(), r.priorNoShowCount())).toList());
    }

    /** NB-233: threshold is a request param, not a persisted setting — no clinic-settings store for
     * report thresholds exists, and a per-request value is genuinely "configurable" without one. */
    @Transactional(readOnly = true)
    public BillingLeakageResponse billingLeakage(UUID tenantId, BigDecimal thresholdAmount) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId); // report days are the clinic's days
        BigDecimal threshold = thresholdAmount == null ? BigDecimal.ZERO : thresholdAmount;
        Instant since = clock.today(zone).minusDays(LEAKAGE_LOOKBACK_DAYS).atStartOfDay(zone).toInstant();
        String rule = "Checked-out procedures whose charge never appears on that visit's invoice, amount >= "
                + threshold + " (last " + LEAKAGE_LOOKBACK_DAYS + " days)";
        List<LeakageRow> rows = repo.billingLeakage(tenantId, since, threshold);
        return new BillingLeakageResponse(rule, threshold, rows.stream()
                .map(r -> new BillingLeakageResponse.Entry(r.procedureOrderId(), r.queueEntryId(), r.patientName(),
                        r.chargeCode(), r.chargeName(), r.amount(), r.completedAt()))
                .toList());
    }

    /** NB-236: Owner-only, gated the same as every other endpoint in this Owner-scoped controller —
     * accessNote states that in the response per the ticket's "printed on the surface" bar. */
    @Transactional(readOnly = true)
    public DoctorPunctualityResponse doctorPunctuality(UUID tenantId) {
        tenantContext.set(tenantId);
        ZoneId zone = clock.zone(tenantId); // report days are the clinic's days
        Instant since = clock.today(zone).minusDays(PUNCTUALITY_LOOKBACK_DAYS).atStartOfDay(zone).toInstant();
        List<DoctorPunctualityRow> rows = repo.doctorPunctuality(tenantId, since, zone);
        return new DoctorPunctualityResponse(PUNCTUALITY_ACCESS_NOTE, rows.stream()
                .map(r -> new DoctorPunctualityResponse.Entry(r.doctorId(), r.doctorName(), r.delayCount(),
                        round1(r.avgDelayMinutes()), r.sameDayRepeatDays()))
                .toList());
    }

    /** NB-237, scoped: CSV export of the two genuinely tabular reports, audited with the row count
     * on every export. Scheduled/emailed delivery needs a job scheduler (NB-308) that doesn't exist. */
    @Transactional
    public String exportCsv(UUID tenantId, UUID callerStaffId, String ipAddress, String reportType, Range period) {
        tenantContext.set(tenantId);
        String csv;
        int rowCount;
        switch (reportType) {
            case "sources" -> {
                List<SourceBreakdownResponse> rows = sourceBreakdown(tenantId, period);
                rowCount = rows.size();
                StringBuilder sb = new StringBuilder("source,visitCount,revenue,tag,bookingCount\n");
                rows.forEach(r -> sb.append(csvField(r.source())).append(',').append(r.visitCount()).append(',').append(r.revenue())
                        .append(',').append(csvField(r.sourceTag() == null ? "" : r.sourceTag())).append(',').append(r.bookingCount() == null ? "" : r.bookingCount()).append('\n'));
                csv = sb.toString();
            }
            case "staff-performance" -> {
                List<StaffPerformanceResponse> rows = staffPerformance(tenantId, callerStaffId, period);
                rowCount = rows.size();
                StringBuilder sb = new StringBuilder("staffName,collected,paymentCount,handledCount,discountCount,overrideCount\n");
                rows.forEach(r -> sb.append(csvField(r.staffName())).append(',').append(r.collected())
                        .append(',').append(r.paymentCount()).append(',').append(r.handledCount())
                        .append(',').append(r.discountCount()).append(',').append(r.overrideCount()).append('\n'));
                csv = sb.toString();
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-report", "Unknown report",
                    "reportType must be 'sources' or 'staff-performance'.");
        }

        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), ipAddress,
                "report.export", "report", null, null, Map.of("reportType", reportType, "rowCount", rowCount));
        return csv;
    }

    private String csvField(String value) {
        String v = value == null ? "" : value.replace("\"", "\"\"");
        return "\"" + v + "\"";
    }

    private double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
