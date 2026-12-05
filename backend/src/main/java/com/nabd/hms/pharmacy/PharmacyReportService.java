package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.pharmacy.dto.PharmacyReportDtos.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-030: the owner's pharmacy reports: stock valuation by item, batch or class (at cost and at MRP), sales and margin by item, supplier
 * or day (net of returns, write-offs apart) and attach-rate per doctor. Hybrid and In-house only (External: 403). Sales read the daily
 * rollups, valuation the batches. Read-only; nothing here writes stock or audits (no state change).
 * shortcut: valuation is the current shelf at each batch's own purchase rate (not a weighted average) and only "as of now"; a past asOf
 * needs a stock snapshot table, add it when the owner asks for month-end valuations.
 */
@Service
public class PharmacyReportService {

    static final int MAX_DAYS = 366;

    private final PharmacyReportRepository repo;
    private final PharmacyModes modes;
    private final TenantContext tenant;
    private final ClinicClock clock;

    PharmacyReportService(PharmacyReportRepository repo, PharmacyModes modes, TenantContext tenant, ClinicClock clock) {
        this.repo = repo;
        this.modes = modes;
        this.tenant = tenant;
        this.clock = clock;
    }

    private UUID gate() {
        UUID t = tenant.current();
        PharmacyModeGuard.check(modes.of(t), PharmacyMode.HYBRID);
        return t;
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    @Transactional(readOnly = true)
    public Valuation valuation(LocalDate asOf, String groupBy) {
        UUID t = gate();
        LocalDate today = clock.clinicDate(t);
        if (asOf != null && !asOf.equals(today)) {
            throw bad("Valuation is available for today only.");
        }
        String g = groupBy == null || groupBy.isBlank() ? "item" : groupBy;
        if (!List.of("item", "batch", "class").contains(g)) {
            throw bad("groupBy must be item, batch or class.");
        }
        Map<String, ValuationRow> out = new LinkedHashMap<>();
        for (var b : repo.batches(t)) {
            String key = switch (g) {
                case "batch" -> b.batchId().toString();
                case "class" -> b.scheduleClass();
                default -> b.itemId().toString();
            };
            ValuationRow row = new ValuationRow(key, switch (g) {
                case "batch" -> b.itemName();
                case "class" -> b.scheduleClass();
                default -> b.itemName();
            }, "batch".equals(g) ? b.batchNo() : null, "batch".equals(g) ? b.expiry() : null, b.qty(), b.cost(), b.mrp());
            out.merge(key, row, (a, n) -> new ValuationRow(a.key(), a.label(), a.batchNo(), a.expiryDate(), a.qtyOnHand() + n.qtyOnHand(),
                    a.valueAtCost().add(n.valueAtCost()), a.valueAtMrp().add(n.valueAtMrp())));
        }
        List<ValuationRow> rows = new ArrayList<>(out.values());
        return new Valuation(today, g, rows, rows.stream().mapToLong(ValuationRow::qtyOnHand).sum(),
                rows.stream().map(ValuationRow::valueAtCost).reduce(BigDecimal.ZERO, BigDecimal::add),
                rows.stream().map(ValuationRow::valueAtMrp).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private LocalDate[] range(UUID t, LocalDate from, LocalDate to) {
        LocalDate end = to != null ? to : clock.clinicDate(t);
        LocalDate start = from != null ? from : end.minusDays(29);
        if (start.isAfter(end)) {
            throw bad("from must not be after to.");
        }
        if (start.plusDays(MAX_DAYS).isBefore(end)) {
            throw bad("The range is at most " + MAX_DAYS + " days.");
        }
        return new LocalDate[]{start, end};
    }

    @Transactional(readOnly = true)
    public Sales sales(LocalDate from, LocalDate to, String groupBy) {
        UUID t = gate();
        String g = groupBy == null || groupBy.isBlank() ? "item" : groupBy;
        if (!List.of("item", "supplier", "day").contains(g)) {
            throw bad("groupBy must be item, supplier or day.");
        }
        LocalDate[] r = range(t, from, to);
        List<SalesRow> rows = repo.sales(t, r[0], r[1], g);
        BigDecimal sales = BigDecimal.ZERO, cogs = BigDecimal.ZERO, wo = BigDecimal.ZERO;
        long qty = 0, ret = 0;
        for (SalesRow s : rows) {
            sales = sales.add(s.netSales());
            cogs = cogs.add(s.cogs());
            wo = wo.add(s.writeOffs());
            qty += s.qtySold();
            ret += s.returns();
        }
        return new Sales(r[0], r[1], g, rows, new SalesRow("total", "Total", qty, ret, sales, cogs, sales.subtract(cogs), wo));
    }

    @Transactional(readOnly = true)
    public AttachRate attachRate(LocalDate from, LocalDate to) {
        UUID t = gate();
        LocalDate[] r = range(t, from, to);
        var rows = repo.attach(t, clock.dayStart(t, r[0]), clock.dayStart(t, r[1].plusDays(1))).stream()
                .map(a -> new AttachRow(a.doctorId(), a.doctorName(), a.signed(), a.dispensed(), rate(a.dispensed(), a.signed()))).toList();
        long signed = rows.stream().mapToLong(AttachRow::signed).sum(), done = rows.stream().mapToLong(AttachRow::dispensed).sum();
        return new AttachRate(r[0], r[1], rows, new AttachRow(null, "All doctors", signed, done, rate(done, signed)));
    }

    private static BigDecimal rate(long num, long den) {
        return den == 0 ? null : BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), 4, RoundingMode.HALF_UP);
    }
}
