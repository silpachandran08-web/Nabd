package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.reports.FlowOverviewRepository.Day;
import com.nabd.hms.reports.dto.OwnerBranchSummaryResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-025: the owner's morning view across the brand's branches. Rollups ONLY: each branch is read through FlowOverviewRepository.days
 * (tenant_daily_metrics, one indexed range read) in that branch's own tenant transaction; this class holds no SQL. The caller must be
 * an active staff member on the built-in Owner role of the clinic they are signed in to (the brand's owner account); anyone else gets
 * 403 and nothing of any branch, so a branch-A staff member never sees branch B.
 * shortcut: owners only; linked staff with reports:view in every branch (the spec's second path) need the PLT-023 brand links, add with that join.
 * shortcut: median wait is the observation-weighted mean of the daily medians (as FlowOverviewService), not an exact range median.
 */
@Service
public class OwnerBranchSummaryService {

    private static final Map<String, Integer> RANGE_DAYS = Map.of("today", 1, "d7", 7, "d30", 30);

    private final DailySummaryRepository directory;
    private final FlowOverviewRepository rollups;
    private final TenantScope tenantScope;
    private final ActorDirectory actors;
    private final ClinicClock clock;

    OwnerBranchSummaryService(DailySummaryRepository directory, FlowOverviewRepository rollups, TenantScope tenantScope, ActorDirectory actors, ClinicClock clock) {
        this.directory = directory;
        this.rollups = rollups;
        this.tenantScope = tenantScope;
        this.actors = actors;
        this.clock = clock;
    }

    private record Agg(UUID id, String label, int visits, BigDecimal revenue, String currency, int noShows, long waitSum, long flowN) {
    }

    /** date = the last day of the range (default: yesterday of the clinic the owner is in); range = today | d7 | d30 ending on that date. */
    public OwnerBranchSummaryResponse summary(UUID tenantId, UUID staffId, LocalDate date, String range) {
        Integer days = RANGE_DAYS.get(range == null ? "today" : range);
        if (days == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation", "Validation failed", "range must be today, d7 or d30.");
        }
        boolean owner = tenantScope.run(tenantId, () -> actors.activeOwners(tenantId).stream().anyMatch(o -> o.id().equals(staffId)));
        if (!owner) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner-required", "Owner only", "The all-branches view is for the clinic owner.", Map.of("code", "OWNER_REQUIRED"));
        }
        LocalDate today = clock.today(tenantId);
        LocalDate to = date == null ? today.minusDays(1) : date;
        if (to.isAfter(today)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation", "Validation failed", "date cannot be in the future.");
        }
        LocalDate from = to.minusDays(days - 1);
        List<Agg> rows = new ArrayList<>();
        for (DailySummaryRepository.Branch b : directory.branches(tenantId)) {
            List<Day> d = inBranchScope(b.id(), () -> rollups.days(b.id(), from, to));
            rows.add(aggregate(b, d));
        }
        String currency = rows.stream().map(Agg::currency).filter(c -> c != null).findFirst().orElse(null);
        boolean oneCurrency = rows.stream().map(Agg::currency).filter(c -> c != null).distinct().count() <= 1;
        List<OwnerBranchSummaryResponse.Branch> out = rows.stream().map(r -> new OwnerBranchSummaryResponse.Branch(r.id(), r.label(), r.visits(),
                minor(r.revenue(), r.currency() == null ? currency : r.currency()), r.currency() == null ? currency : r.currency(), r.noShows(), wait(r.waitSum(), r.flowN()))).toList();
        BigDecimal revenue = rows.stream().map(Agg::revenue).reduce(BigDecimal.ZERO, BigDecimal::add);
        OwnerBranchSummaryResponse.Total total = new OwnerBranchSummaryResponse.Total(rows.stream().mapToInt(Agg::visits).sum(),
                oneCurrency ? minor(revenue, currency) : 0, oneCurrency ? currency : null, rows.stream().mapToInt(Agg::noShows).sum(),
                wait(rows.stream().mapToLong(Agg::waitSum).sum(), rows.stream().mapToLong(Agg::flowN).sum()));
        return new OwnerBranchSummaryResponse(to, range == null ? "today" : range, from, out, total);
    }

    private static Agg aggregate(DailySummaryRepository.Branch b, List<Day> days) {
        BigDecimal revenue = BigDecimal.ZERO;
        long waitSum = 0;
        long flowN = 0;
        String currency = null;
        for (Day d : days) {
            revenue = revenue.add(d.billed().subtract(d.tax())); // revenue = billed minus tax, as the ADM-041 overview
            currency = d.currency() != null ? d.currency() : currency;
            if (d.waitS() != null) {
                waitSum += (long) d.waitS() * d.flowN();
                flowN += d.flowN();
            }
        }
        return new Agg(b.id(), b.name(), days.stream().mapToInt(Day::visits).sum(), revenue, currency, days.stream().mapToInt(Day::noShows).sum(), waitSum, flowN);
    }

    private static long minor(BigDecimal major, String currency) {
        int digits = currency == null ? 2 : Currency.getInstance(currency).getDefaultFractionDigits();
        return major.movePointRight(digits).setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static Integer wait(long waitSum, long flowN) {
        return flowN == 0 ? null : BigDecimal.valueOf(waitSum).divide(BigDecimal.valueOf(flowN * 60), 0, RoundingMode.HALF_UP).intValue();
    }

    /** The request's transaction binder pins the caller's tenant; each branch read runs with no signed-in context so TenantScope binds that branch (worker-style). */
    private List<Day> inBranchScope(UUID branchId, java.util.function.Supplier<List<Day>> work) {
        var saved = org.springframework.security.core.context.SecurityContextHolder.getContext();
        org.springframework.security.core.context.SecurityContextHolder.setContext(org.springframework.security.core.context.SecurityContextHolder.createEmptyContext());
        try {
            return tenantScope.run(branchId, work);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.setContext(saved);
        }
    }
}
