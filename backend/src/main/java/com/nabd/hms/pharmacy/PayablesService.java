package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.PayablesRepository.BillRow;
import com.nabd.hms.pharmacy.dto.PayablesDtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PHL-028: what the pharmacy owes each supplier. A goods receipt is the supplier's bill. The supplier's own invoice total is matched against
 * the receipt subtotal within the clinic's tolerance (default 1%); a payment is allocated to bills and may never allocate more than a bill's
 * open amount; payments made on account and posted supplier returns (debit notes) offset the oldest bills first. Not accounting: the month
 * export (CSV) is what goes to the owner's accountant. Receipts that carry no supplier id (a bill typed by name only) are not payables.
 */
@Service
public class PayablesService {

    private static final Set<String> METHODS = Set.of("cash", "bank", "upi", "cheque");
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final PayablesRepository repo;
    private final PharmacyModes modes;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    PayablesService(PayablesRepository repo, PharmacyModes modes, TenantContext tenant, ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.modes = modes;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private static ApiException overAllocation(String detail, UUID receiptId) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "over-allocation", "Payment is more than is owed", detail,
                receiptId == null ? Map.of() : Map.of("receiptId", receiptId));
    }

    @Transactional(readOnly = true)
    public List<PayablesDtos.SupplierPayable> payables(LocalDate asOf) {
        UUID t = tenant.current();
        LocalDate day = asOf == null ? clock.today(t) : asOf;
        var before = clock.dayStart(t, day.plusDays(1));
        Map<UUID, List<BillRow>> bySupplier = repo.bills(t, null, day, before).stream()
                .collect(Collectors.groupingBy(BillRow::supplierId, LinkedHashMap::new, Collectors.toList()));
        var payments = repo.paymentTotals(t, before);
        var debits = repo.debitNotes(t, before);
        var names = repo.supplierNames(t);
        Set<UUID> ids = new LinkedHashSet<>(bySupplier.keySet());
        ids.addAll(payments.keySet());
        ids.addAll(debits.keySet());
        List<PayablesDtos.SupplierPayable> out = new ArrayList<>();
        for (UUID s : ids) {
            List<BillRow> bills = bySupplier.getOrDefault(s, List.of());
            var paid = payments.getOrDefault(s, new PayablesRepository.PaymentTotals(ZERO, ZERO));
            BigDecimal debit = debits.getOrDefault(s, ZERO);
            BigDecimal billed = bills.stream().map(BillRow::amount).reduce(ZERO, BigDecimal::add);
            BigDecimal due = billed.subtract(paid.paid()).subtract(debit).setScale(2, RoundingMode.HALF_UP);
            if (due.signum() == 0) {
                continue;
            }
            // On-account money (paid but not allocated) and debit notes take the oldest open bills first.
            BigDecimal credit = paid.paid().subtract(paid.allocated()).add(debit);
            BigDecimal[] b = {ZERO, ZERO, ZERO, ZERO};
            for (BillRow bill : bills) { // bills() is oldest first
                BigDecimal open = bill.amount().subtract(bill.allocated()).max(ZERO);
                BigDecimal used = open.min(credit);
                credit = credit.subtract(used);
                open = open.subtract(used);
                long age = ChronoUnit.DAYS.between(bill.billDate(), day);
                int k = age <= 30 ? 0 : age <= 60 ? 1 : age <= 90 ? 2 : 3;
                b[k] = b[k].add(open);
            }
            out.add(new PayablesDtos.SupplierPayable(s, names.getOrDefault(s, bills.isEmpty() ? "Supplier" : bills.get(0).supplierName()), due,
                    new PayablesDtos.Buckets(b[0], b[1], b[2], b[3]), bills.size(), (int) bills.stream().filter(x -> "mismatch".equals(x.matchStatus())).count()));
        }
        out.sort(Comparator.comparing(PayablesDtos.SupplierPayable::due).reversed());
        return out;
    }

    /** The supplier's bills, newest first; openOnly keeps the ones with something left to pay. */
    @Transactional(readOnly = true)
    public List<PayablesDtos.Bill> bills(UUID supplierId, boolean openOnly) {
        UUID t = tenant.current();
        LocalDate today = clock.today(t);
        List<PayablesDtos.Bill> out = repo.bills(t, supplierId, today, clock.dayStart(t, today.plusDays(1))).stream().map(PayablesService::toDto)
                .filter(b -> !openOnly || b.outstanding().signum() > 0).collect(Collectors.toCollection(ArrayList::new));
        java.util.Collections.reverse(out);
        return out;
    }

    private static PayablesDtos.Bill toDto(BillRow r) {
        return new PayablesDtos.Bill(r.id(), r.billNumber(), r.billDate(), r.dueDate(), r.subtotal(), r.billTotal(), r.amount(), r.matchStatus(), r.variancePct(),
                r.allocated(), r.amount().subtract(r.allocated()));
    }

    /** Records the supplier's invoice total on a receipt and matches it against the receipt subtotal. */
    @Transactional
    public PayablesDtos.Bill recordBill(UUID staffId, String ip, UUID receiptId, PayablesDtos.BillRequest req) {
        UUID t = gate();
        BillRow r = repo.lockBills(t, List.of(receiptId)).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("The goods receipt was not found, or it has no supplier to pay."));
        BigDecimal total = req.billTotal().setScale(2, RoundingMode.HALF_UP);
        if (total.compareTo(r.allocated()) < 0) {
            throw overAllocation("The bill total is less than the payments already allocated to it.", receiptId);
        }
        BigDecimal pct = r.subtotal().signum() == 0 ? (total.signum() == 0 ? ZERO : new BigDecimal("100.00"))
                : total.subtract(r.subtotal()).multiply(BigDecimal.valueOf(100)).divide(r.subtotal(), 2, RoundingMode.HALF_UP);
        BigDecimal exactPct = r.subtotal().signum() == 0 ? pct : total.subtract(r.subtotal()).multiply(BigDecimal.valueOf(100)).divide(r.subtotal(), 8, RoundingMode.HALF_UP);
        String status = exactPct.abs().compareTo(repo.tolerancePct(t)) <= 0 ? "matched" : "mismatch"; // compare unrounded: 1.0001% is over a 1% tolerance
        LocalDate due = req.dueDate() != null ? req.dueDate() : r.billDate().plusDays(repo.paymentTerms(t, r.supplierId()).orElse(30));
        repo.setBill(t, receiptId, total, pct, status, due);
        record(t, staffId, ip, "pharmacy.supplier_bill_recorded", "goods_receipt", receiptId, Map.of("billTotal", total, "matchStatus", status, "variancePct", pct));
        return toDto(repo.lockBills(t, List.of(receiptId)).get(0));
    }

    @Transactional
    public PayablesDtos.Payment recordPayment(UUID staffId, String ip, PayablesDtos.PaymentRequest req) {
        UUID t = gate();
        String method = req.method().trim().toLowerCase(java.util.Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw bad("The payment method must be cash, bank, upi or cheque.");
        }
        repo.paymentTerms(t, req.supplierId()).orElseThrow(() -> ApiException.notFound("The supplier was not found."));
        List<PayablesDtos.Allocation> allocs = req.allocations() == null ? List.of() : req.allocations();
        Set<UUID> seen = new HashSet<>();
        BigDecimal allocated = ZERO;
        for (var a : allocs) {
            if (!seen.add(a.receiptId())) {
                throw bad("A bill can appear only once in a payment.");
            }
            allocated = allocated.add(a.amount());
        }
        if (allocated.compareTo(req.amount()) > 0) {
            throw overAllocation("The allocations add up to more than the payment.", null);
        }
        Map<UUID, BillRow> locked = repo.lockBills(t, new ArrayList<>(seen)).stream().collect(Collectors.toMap(BillRow::id, b -> b));
        for (var a : allocs) {
            BillRow b = locked.get(a.receiptId());
            if (b == null) {
                throw ApiException.notFound("A bill in the allocations was not found.");
            }
            if (!b.supplierId().equals(req.supplierId())) {
                throw bad("A bill in the allocations belongs to another supplier.");
            }
            if (a.amount().compareTo(b.amount().subtract(b.allocated())) > 0) {
                throw overAllocation("An allocation is more than the bill has left to pay.", b.id());
            }
        }
        BigDecimal amount = req.amount().setScale(2, RoundingMode.HALF_UP);
        String ref = req.reference() == null || req.reference().isBlank() ? null : req.reference().trim();
        UUID id = repo.insertPayment(t, req.supplierId(), amount, method, ref, staffId);
        for (var a : allocs) {
            repo.insertAllocation(t, id, a.receiptId(), a.amount().setScale(2, RoundingMode.HALF_UP));
        }
        record(t, staffId, ip, "pharmacy.supplier_payment_recorded", "supplier_payment", id,
                Map.of("supplierId", req.supplierId(), "amount", amount, "method", method, "allocationCount", allocs.size()));
        return new PayablesDtos.Payment(id, req.supplierId(), amount, method, ref, repo.paidAt(t, id), amount.subtract(allocated).setScale(2, RoundingMode.HALF_UP));
    }

    /** CSV of a month's bills, payments and debit notes (month = yyyy-MM), in the clinic's days. */
    @Transactional
    public String export(UUID staffId, String ip, String month) {
        UUID t = gate();
        YearMonth ym;
        try {
            ym = month == null || month.isBlank() ? YearMonth.from(clock.today(t)) : YearMonth.parse(month.trim());
        } catch (DateTimeParseException e) {
            throw bad("The month must look like 2026-12.");
        }
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1);
        var rows = repo.ledger(t, from, to, clock.dayStart(t, from), clock.dayStart(t, to), clock.zone(t));
        rows.sort(Comparator.comparing(PayablesRepository.ExportRow::date));
        StringBuilder sb = new StringBuilder("type,date,supplier,reference,method,amount,match_status,variance_pct\n");
        for (var r : rows) {
            sb.append(r.kind()).append(',').append(r.date()).append(',').append(csv(r.supplier())).append(',').append(csv(r.reference())).append(',')
                    .append(csv(r.method())).append(',').append(r.amount().toPlainString()).append(',').append(csv(r.matchStatus())).append(',')
                    .append(r.variancePct() == null ? "" : r.variancePct().toPlainString()).append('\n');
        }
        record(t, staffId, ip, "pharmacy.payables_exported", "pharmacy_report", null, Map.of("month", ym.toString(), "rowCount", rows.size()));
        return sb.toString();
    }

    private UUID gate() {
        UUID t = tenant.current();
        PharmacyModeGuard.check(modes.of(t), PharmacyMode.HYBRID);
        return t;
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        String v = !value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private void record(UUID t, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        String[] actor = actors.findActor(t, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(t, "staff", staffId, actor[0], actor[1], ip, action, entity, id, null, after);
    }
}
