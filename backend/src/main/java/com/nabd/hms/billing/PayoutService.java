package com.nabd.hms.billing;

import com.nabd.hms.billing.PayoutRepository.NewLine;
import com.nabd.hms.billing.PayoutRepository.RuleRow;
import com.nabd.hms.billing.PayoutRepository.Source;
import com.nabd.hms.billing.PayoutRepository.StatementRow;
import com.nabd.hms.billing.document.EstimatePdf;
import com.nabd.hms.billing.dto.Payouts;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * FIN-033: revenue-share rules per doctor and a monthly payout statement the owner approves.
 * Basis per source line (tax excluded, DEC pending): collected = the line's taxable value times the net money recorded against its invoice in the
 * month (refund rows are negative, so a later refund is a negative line on the next statement); billed = the taxable value of invoices created in the
 * month, less credit notes issued in the month. A fixed rule pays fixedMinor per unit (scaled by the collected fraction for a collected rule).
 * Rounding is half-up per line (DEC pending). The invoice's doctor is the attribution (no line performer exists yet).
 * Doctors with no rules get no statement. An approved statement is immutable (trigger V4900) and is never rebuilt.
 */
@Service
public class PayoutService {

    public static final String OWNER_ROLE = "Owner";
    public static final String APPROVE_TARGET = "payout:approve:";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PayoutRepository repo;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final StepUpVerifier stepUp;

    PayoutService(PayoutRepository repo, TenantContext tenantContext, ClinicClock clock, ActorDirectory actors, AuditService audit, EventPublisher events,
                  StepUpVerifier stepUp) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.stepUp = stepUp;
    }

    // ---- rules ----

    @Transactional(readOnly = true)
    public Payouts.RulesResponse rules(UUID doctorId) {
        return new Payouts.RulesResponse(repo.activeRules(tenantContext.current(), doctorId).stream().map(PayoutService::dto).toList());
    }

    /** Replaces the doctor's rule set. Rules that are in the request unchanged are kept; others are added; the rest are deleted, or retired when a
     * statement used them. 422 OVERLAPPING_RULES when two rules for the same scope and reference overlap in time. */
    @Transactional
    public Payouts.RulesResponse setRules(UUID staffId, String ip, UUID doctorId, List<Payouts.Rule> rules) {
        UUID tenantId = tenantContext.current();
        requireOwner(tenantId, staffId);
        if (!repo.doctorExists(tenantId, doctorId)) {
            throw ApiException.notFound("Doctor not found.");
        }
        if (rules.size() > 50) throw bad("At most 50 rules per doctor.");
        rules.forEach(PayoutService::validate);
        checkOverlap(rules);
        List<RuleRow> active = new ArrayList<>(repo.activeRules(tenantId, doctorId));
        List<Payouts.Rule> toAdd = new ArrayList<>();
        for (Payouts.Rule r : rules) {
            RuleRow same = active.stream().filter(a -> same(a, r)).findFirst().orElse(null);
            if (same == null) toAdd.add(r); else active.remove(same);
        }
        for (RuleRow gone : active) { // not in the request any more
            if (repo.ruleUsed(tenantId, gone.id())) repo.retireRule(tenantId, gone.id()); else repo.deleteRule(tenantId, gone.id());
        }
        toAdd.forEach(r -> repo.insertRule(tenantId, doctorId, r, staffId));
        record(tenantId, staffId, ip, "billing.payout_rules_set", "payout_rule", doctorId, Map.of("doctorId", doctorId, "rules", rules.size()));
        return rules(doctorId);
    }

    private static void validate(Payouts.Rule r) {
        if (!List.of("head", "category", "all").contains(r.scope())) throw bad("scope is head, category or all.");
        if (!List.of("collected", "billed").contains(r.basis())) throw bad("basis is collected or billed.");
        boolean all = "all".equals(r.scope());
        if (all == (r.ref() != null && !r.ref().isBlank())) throw bad("ref is required for head and category and not allowed for all.");
        if ((r.percent() == null) == (r.fixedMinor() == null)) throw bad("Give exactly one of percent and fixedMinor.");
        if (r.percent() != null && (r.percent().signum() < 0 || r.percent().compareTo(HUNDRED) > 0 || r.percent().scale() > 2)) throw bad("percent is 0 to 100 with at most 2 decimals.");
        if (r.fixedMinor() != null && r.fixedMinor() < 0) throw bad("fixedMinor cannot be negative.");
        if (r.effectiveTo() != null && r.effectiveTo().isBefore(r.effectiveFrom())) throw bad("effectiveTo is before effectiveFrom.");
    }

    private static void checkOverlap(List<Payouts.Rule> rules) {
        for (int i = 0; i < rules.size(); i++) {
            for (int j = i + 1; j < rules.size(); j++) {
                Payouts.Rule a = rules.get(i), b = rules.get(j);
                if (a.scope().equals(b.scope()) && Objects.equals(norm(a.ref()), norm(b.ref()))
                        && !a.effectiveFrom().isAfter(end(b)) && !b.effectiveFrom().isAfter(end(a))) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "overlapping-rules", "Overlapping rules",
                            "Two rules for the same service overlap in time. End the earlier one before the next starts.", Map.of("code", "OVERLAPPING_RULES"));
                }
            }
        }
    }

    private static LocalDate end(Payouts.Rule r) {
        return r.effectiveTo() == null ? LocalDate.MAX : r.effectiveTo();
    }

    private static String norm(String s) {
        return s == null ? null : s.trim();
    }

    private static boolean same(RuleRow a, Payouts.Rule r) {
        return a.scope().equals(r.scope()) && Objects.equals(a.ref(), norm(r.ref())) && a.basis().equals(r.basis())
                && (a.percent() == null ? r.percent() == null : r.percent() != null && a.percent().compareTo(r.percent()) == 0)
                && Objects.equals(a.fixedMinor(), r.fixedMinor()) && a.from().equals(r.effectiveFrom()) && Objects.equals(a.to(), r.effectiveTo());
    }

    private static Payouts.Rule dto(RuleRow r) {
        return new Payouts.Rule(r.id(), r.scope(), r.ref(), r.basis(), r.percent(), r.fixedMinor(), r.from(), r.to());
    }

    // ---- statements ----

    /** (Re)builds the draft statement of every doctor who has rules, for the clinic month "YYYY-MM"; approved statements are left alone.
     * Returns the statements that exist for the month afterwards (drafts rebuilt, approved untouched). */
    @Transactional
    public List<Payouts.Statement> generate(String month) {
        UUID tenantId = tenantContext.current();
        YearMonth ym = parse(month);
        Instant from = clock.dayStart(tenantId, ym.atDay(1));
        Instant to = clock.dayStart(tenantId, ym.plusMonths(1).atDay(1));
        List<Payouts.Statement> out = new ArrayList<>();
        List<UUID> doctors = new ArrayList<>(repo.doctorsWithRules(tenantId));
        doctors.sort(Comparator.naturalOrder());
        for (UUID doctor : doctors) {
            StatementRow existing = repo.statement(tenantId, doctor, month).orElse(null);
            if (existing != null && "approved".equals(existing.status())) {
                out.add(summary(tenantId, existing));
                continue;
            }
            List<RuleRow> rules = repo.activeRules(tenantId, doctor);
            List<NewLine> lines = new ArrayList<>();
            String currency = null;
            for (Source s : repo.collectedSources(tenantId, doctor, from, to)) {
                currency = s.currency();
                line(tenantId, rules, "collected", s, 1, lines);
            }
            for (Source s : repo.billedSources(tenantId, doctor, from, to)) {
                currency = s.currency();
                line(tenantId, rules, "billed", s, 1, lines);
            }
            for (Source s : repo.creditSources(tenantId, doctor, from, to)) {
                currency = s.currency();
                line(tenantId, rules, "billed", s, -1, lines);
            }
            if (existing != null) repo.deleteDraft(tenantId, existing.id());
            if (lines.isEmpty()) continue;
            long gross = lines.stream().mapToLong(NewLine::basisMinor).reduce(0L, Math::addExact);
            long share = lines.stream().mapToLong(NewLine::shareMinor).reduce(0L, Math::addExact);
            UUID id = repo.insertDraft(tenantId, doctor, month, gross, share, currency);
            repo.insertLines(tenantId, id, lines);
            out.add(summary(tenantId, repo.statement(tenantId, id).orElseThrow()));
        }
        return out;
    }

    private void line(UUID tenantId, List<RuleRow> rules, String basis, Source s, int sign, List<NewLine> out) {
        try {
            lineUnchecked(tenantId, rules, basis, s, sign, out);
        } catch (ArithmeticException e) { // a rule amount too large for a long: a clear 400, not a 500
            throw bad("A payout rule produces an amount that is too large.");
        }
    }

    private void lineUnchecked(UUID tenantId, List<RuleRow> rules, String basis, Source s, int sign, List<NewLine> out) {
        LocalDate on = clock.clinicDate(tenantId, s.at());
        RuleRow rule = rules.stream().filter(r -> r.basis().equals(basis) && !on.isBefore(r.from()) && (r.to() == null || !on.isAfter(r.to()))
                        && ("all".equals(r.scope()) || ("head".equals(r.scope()) && r.ref().equals(s.chargeCode()))
                        || ("category".equals(r.scope()) && r.ref().equals(s.category()))))
                .max(Comparator.comparingInt(r -> "head".equals(r.scope()) ? 2 : "category".equals(r.scope()) ? 1 : 0)).orElse(null);
        if (rule == null) return;
        BigDecimal fraction = "collected".equals(basis) ? BigDecimal.valueOf(s.collectedMinor()).divide(BigDecimal.valueOf(s.invoiceTotalMinor()), 12, RoundingMode.HALF_UP) : BigDecimal.ONE;
        long basisMinor = BigDecimal.valueOf(s.taxableMinor()).multiply(fraction).setScale(0, RoundingMode.HALF_UP).longValueExact() * sign;
        long share = rule.percent() != null
                ? BigDecimal.valueOf(basisMinor).multiply(rule.percent()).divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact()
                : BigDecimal.valueOf(rule.fixedMinor()).multiply(BigDecimal.valueOf((long) s.quantity())).multiply(fraction).setScale(0, RoundingMode.HALF_UP).longValueExact() * sign;
        if (basisMinor == 0 && share == 0) return;
        out.add(new NewLine(s.invoiceLineId(), s.creditNoteLineId(), basisMinor, share, rule.id()));
    }

    @Transactional(readOnly = true)
    public Payouts.ListResponse list(String month, UUID doctorId, String cursor) {
        UUID tenantId = tenantContext.current();
        String afterPeriod = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] c = cursor.split("_", 2);
                afterPeriod = c[0];
                afterId = UUID.fromString(c[1]);
            } catch (RuntimeException e) {
                throw bad("cursor is not valid.");
            }
        }
        if (month != null) parse(month);
        List<StatementRow> rows = repo.list(tenantId, month, doctorId, afterPeriod, afterId, 51);
        boolean more = rows.size() > 50;
        List<StatementRow> page = more ? rows.subList(0, 50) : rows;
        Map<UUID, ActorDirectory.Actor> names = actors.findActors(tenantId, page.stream().map(StatementRow::doctorId).distinct().toList());
        StatementRow last = page.isEmpty() ? null : page.get(page.size() - 1);
        return new Payouts.ListResponse(page.stream().map(r -> summary(r, names.get(r.doctorId()))).toList(), more ? last.period() + "_" + last.id() : null);
    }

    @Transactional(readOnly = true)
    public Payouts.Detail detail(UUID id) {
        UUID tenantId = tenantContext.current();
        StatementRow s = repo.statement(tenantId, id).orElseThrow(() -> ApiException.notFound("Statement not found."));
        return new Payouts.Detail(summary(tenantId, s), repo.lines(tenantId, id), repo.adjustments(tenantId, id), null);
    }

    /** Owner only; needs a step-up token for this statement (single use). Adjustments need a reason. The statement is locked from here on. */
    @Transactional
    public Payouts.Detail approve(UUID staffId, String ip, UUID id, List<Payouts.Adjustment> adjustments, String stepUpToken) {
        UUID tenantId = tenantContext.current();
        requireOwner(tenantId, staffId);
        StepUpVerifier.StepUp su = stepUp.requireFor(stepUpToken, staffId, APPROVE_TARGET + id);
        List<Payouts.Adjustment> adj = adjustments == null ? List.of() : adjustments;
        if (adj.size() > 20) throw bad("At most 20 adjustments.");
        for (Payouts.Adjustment a : adj) {
            if (a.amountMinor() == null || a.amountMinor() == 0) throw bad("An adjustment needs a non-zero amount.");
            if (a.reason() == null || a.reason().isBlank() || a.reason().length() > 500) throw bad("An adjustment needs a reason (up to 500 characters).");
        }
        StatementRow s = repo.lockStatement(tenantId, id).orElseThrow(() -> ApiException.notFound("Statement not found."));
        if ("approved".equals(s.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-approved", "Already approved", "This statement is already approved.", Map.of("code", "ALREADY_APPROVED"));
        }
        long total = 0;
        try { // reject before any insert: an overflowing sum must not wrap
            for (Payouts.Adjustment a : adj) total = Math.addExact(total, a.amountMinor());
            Math.addExact(total, s.shareMinor());
        } catch (ArithmeticException e) { throw bad("Adjustments are too large."); }
        total = 0;
        for (Payouts.Adjustment a : adj) {
            repo.insertAdjustment(tenantId, id, a.amountMinor(), a.reason().strip(), staffId);
            total = Math.addExact(total, a.amountMinor());
        }
        try {
            repo.approve(tenantId, id, total, staffId, su.assertionId());
        } catch (DuplicateKeyException reused) {
            throw new ApiException(HttpStatus.FORBIDDEN, "STEP_UP_REUSED", "STEP_UP_REUSED", "This confirmation was already used. Confirm again.");
        }
        record(tenantId, staffId, ip, "billing.payout_statement_approved", "payout_statement", id,
                Map.of("doctorId", s.doctorId(), "period", s.period(), "shareMinor", s.shareMinor(), "adjustmentsMinor", total, "adjustments", adj.size()));
        events.publish(tenantId, DomainEventType.PAYOUT_STATEMENT_APPROVED, id, Map.of("statementId", id, "doctorRef", s.doctorId(), "period", s.period()));
        return detail(id);
    }

    /** Approved statements only. format csv or pdf. Money is shown as decimal in the currency's minor-unit scale. */
    @Transactional
    public Export export(UUID staffId, String ip, UUID id, String format) {
        UUID tenantId = tenantContext.current();
        if (!List.of("csv", "pdf").contains(format)) throw bad("format is csv or pdf.");
        Payouts.Detail d = detail(id);
        if (!"approved".equals(d.statement().status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-approved", "Not approved", "Only an approved statement can be exported.", Map.of("code", "NOT_APPROVED"));
        }
        boolean csv = "csv".equals(format);
        int scale = scale(d.statement().currency());
        List<String> rows = new ArrayList<>();
        Payouts.Statement st = d.statement();
        rows.add("Payout statement " + st.period() + " - " + st.doctorName() + " (" + st.currency() + ")");
        rows.add("");
        rows.add(csv ? "kind,invoice,charge_code,charge_name,basis,share" : "Kind  Invoice  Code  Name  Basis  Share");
        for (Payouts.Line l : d.lines()) {
            rows.add(csv
                    ? String.join(",", l.kind(), csvCell(l.invoiceNumber()), csvCell(l.chargeCode()), csvCell(l.chargeName()), money(l.basisMinor(), scale), money(l.shareMinor(), scale))
                    : l.kind() + "  " + l.invoiceNumber() + "  " + l.chargeCode() + "  " + l.chargeName() + "  " + money(l.basisMinor(), scale) + "  " + money(l.shareMinor(), scale));
        }
        for (Payouts.AdjustmentItem a : d.adjustments()) {
            rows.add(csv ? String.join(",", "adjustment", "", "", csvCell(a.reason()), "", money(a.amountMinor(), scale))
                    : "Adjustment  " + a.reason() + "  " + money(a.amountMinor(), scale));
        }
        rows.add(csv ? String.join(",", "total", "", "", "", money(st.grossMinor(), scale), money(st.payableMinor(), scale))
                : "Total  basis " + money(st.grossMinor(), scale) + "  payable " + money(st.payableMinor(), scale));
        record(tenantId, staffId, ip, "billing.payout_statement_exported", "payout_statement", id, Map.of("format", format, "period", st.period()));
        byte[] body = csv ? (String.join("\r\n", rows.subList(2, rows.size())) + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
                : EstimatePdf.render(rows);
        return new Export(body, csv ? "text/csv" : "application/pdf", "payout-" + st.period() + "-" + id.toString().substring(0, 8) + "." + format);
    }

    public record Export(byte[] body, String contentType, String filename) {
    }

    // ---- helpers ----

    private Payouts.Statement summary(UUID tenantId, StatementRow r) {
        return summary(r, actors.findActor(tenantId, r.doctorId()).orElse(null));
    }

    private static Payouts.Statement summary(StatementRow r, ActorDirectory.Actor doctor) {
        return new Payouts.Statement(r.id(), r.doctorId(), doctor == null ? null : doctor.name(), r.period(), r.status(), r.grossMinor(), r.shareMinor(),
                r.adjustmentsMinor(), r.shareMinor() + r.adjustmentsMinor(), r.currency(), r.approvedAt());
    }

    private void requireOwner(UUID tenantId, UUID staffId) {
        String role = actors.findActor(tenantId, staffId).map(ActorDirectory.Actor::role).orElse("");
        if (!OWNER_ROLE.equals(role)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner-required", "Owner only", "Only the owner can manage or approve payouts.", Map.of("code", "OWNER_REQUIRED"));
        }
    }

    private static YearMonth parse(String month) {
        try {
            return YearMonth.parse(month);
        } catch (DateTimeParseException | NullPointerException e) {
            throw bad("month is YYYY-MM.");
        }
    }

    private static int scale(String currency) {
        return switch (currency == null ? "" : currency) {
            case "KWD", "BHD", "OMR", "JOD", "TND" -> 3;
            case "JPY" -> 0;
            default -> 2;
        };
    }

    private static String money(long minor, int scale) {
        return BigDecimal.valueOf(minor, scale).toPlainString();
    }

    private static String csvCell(String v) {
        String s = v == null ? "" : v;
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s; // spreadsheet formula injection
        return s.contains(",") || s.contains("\"") || s.contains("\n") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, action, entity, id, null, after);
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
