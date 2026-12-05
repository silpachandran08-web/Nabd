package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabQcRepository.Lot;
import com.nabd.hms.lab.LabQcRepository.Point;
import com.nabd.hms.lab.LabQcRepository.SummaryRow;
import com.nabd.hms.lab.LabQcRepository.Target;
import com.nabd.hms.lab.LabQcRepository.Violation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PHL-054: daily QC. A run's values are turned into z-scores against the lot's target, the Westgard multirule (LabWestgard) is applied
 * per analyte on the stream of that analyte and analyser, and a rejection blocks validation (LabQcGate) until a corrective action is
 * recorded and a later run of the same analyte and analyser passes. Runs and violations are history: nothing is edited or deleted.
 * After a corrective action the rule history restarts (the stream before the fix no longer counts); this is the usual practice after
 * recalibration, NEEDS LAB-DIRECTOR CHECK before NABL use.
 */
@Service
@Transactional
public class LabQcService {

    public record TargetBody(UUID testId, int level, BigDecimal mean, BigDecimal sd) {
    }

    public record LotBody(String material, String lotNo, LocalDate expiry, List<TargetBody> targets) {
    }

    public record ResultBody(UUID testId, int level, BigDecimal value) {
    }

    public record RunBody(UUID analyserId, UUID lotId, List<ResultBody> results) {
    }

    public record LotView(UUID id, String material, String lotNo, LocalDate expiry, List<Target> targets) {
    }

    public record Evaluation(UUID testId, String status, String rule, List<String> rules) {
    }

    public record RunRecorded(UUID runId, List<Evaluation> evaluations) {
    }

    public record Chart(UUID testId, UUID lotId, List<Target> targets, List<ChartPoint> points) {
    }

    public record ChartPoint(UUID runId, Instant runAt, int level, BigDecimal value, BigDecimal z, UUID analyserId, List<String> rules, String status) {
    }

    public record SummaryLine(String test, int level, String lot, long n, BigDecimal mean, BigDecimal sd, BigDecimal targetMean, BigDecimal cvPct, BigDecimal biasPct) {
    }

    public record Pdf(byte[] bytes, String month) {
    }

    private final LabQcRepository repo;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    LabQcService(LabQcRepository repo, TenantContext tenantContext, ClinicClock clock, AuditService audit, EventPublisher events, ActorDirectory actors) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    public UUID createLot(UUID staffId, String ip, LotBody b) {
        UUID tenantId = tenantContext.current();
        if (b.targets() == null || b.targets().isEmpty()) throw bad("Enter at least one target (analyte, level, mean and SD).");
        Set<String> seen = new HashSet<>();
        for (TargetBody t : b.targets()) {
            if (t.level() < 1 || t.level() > 3) throw bad("Level must be 1 to 3.");
            if (t.mean() == null || t.sd() == null || t.sd().signum() <= 0) throw bad("Each target needs a mean and an SD above zero.");
            if (!seen.add(t.testId() + ":" + t.level())) throw bad("An analyte and level can have one target per lot.");
            if (!repo.testExists(tenantId, t.testId())) throw ApiException.notFound("Lab test not found.");
        }
        UUID id;
        try {
            id = repo.insertLot(tenantId, b.material().strip(), b.lotNo().strip(), b.expiry(), staffId);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "qc-lot-exists", "Lot exists", "This material and lot number is already registered.");
        }
        b.targets().forEach(t -> repo.insertTarget(tenantId, id, new Target(t.testId(), null, t.level(), t.mean(), t.sd())));
        record(tenantId, staffId, ip, "lab.qc_lot_created", "lab_qc_lot", id, Map.of(), Map.of("material", b.material().strip(), "lotNo", b.lotNo().strip(), "targets", b.targets().size()));
        return id;
    }

    @Transactional(readOnly = true)
    public List<LotView> lots() {
        UUID tenantId = tenantContext.current();
        return repo.lots(tenantId).stream().map(l -> new LotView(l.id(), l.material(), l.lotNo(), l.expiry(), repo.targets(tenantId, l.id()))).toList();
    }

    public RunRecorded recordRun(UUID staffId, String ip, RunBody b) {
        UUID tenantId = tenantContext.current();
        Lot lot = repo.lot(tenantId, b.lotId()).orElseThrow(() -> ApiException.notFound("QC lot not found."));
        if (lot.expiry() != null && lot.expiry().isBefore(clock.today(tenantId))) {
            throw new ApiException(HttpStatus.CONFLICT, "qc-lot-expired", "Lot expired", "This QC lot has expired; register the new lot.");
        }
        if (b.results() == null || b.results().isEmpty()) throw bad("Enter at least one QC value.");
        Map<String, Target> targets = repo.targets(tenantId, lot.id()).stream().collect(Collectors.toMap(t -> t.testId() + ":" + t.level(), t -> t));
        Map<UUID, List<ResultBody>> byTest = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (ResultBody r : b.results()) {
            if (r.value() == null) throw bad("Every QC result needs a value.");
            if (!targets.containsKey(r.testId() + ":" + r.level())) throw bad("The lot has no target for this analyte and level.");
            if (!seen.add(r.testId() + ":" + r.level())) throw bad("An analyte and level can be entered once per run.");
            byTest.computeIfAbsent(r.testId(), k -> new ArrayList<>()).add(r);
        }
        Instant now = clock.now();
        UUID runId = repo.insertRun(tenantId, b.analyserId(), lot.id(), staffId, now);
        List<Evaluation> out = new ArrayList<>();
        List<UUID> rejected = new ArrayList<>();
        Set<String> rejectRules = new java.util.LinkedHashSet<>();
        for (Map.Entry<UUID, List<ResultBody>> e : byTest.entrySet()) {
            UUID testId = e.getKey();
            repo.lockStream(tenantId, testId, b.analyserId());
            List<ResultBody> levels = e.getValue().stream().sorted(java.util.Comparator.comparingInt(ResultBody::level)).toList();
            List<BigDecimal> history = repo.history(tenantId, testId, b.analyserId());
            List<BigDecimal> zs = new ArrayList<>();
            for (ResultBody r : levels) {
                Target t = targets.get(testId + ":" + r.level());
                BigDecimal z = LabWestgard.z(r.value(), t.mean(), t.sd());
                zs.add(z);
                repo.insertResult(tenantId, runId, testId, r.level(), r.value(), z);
            }
            LabWestgard.Evaluation ev = LabWestgard.evaluate(history, zs);
            for (String rule : ev.rules()) repo.insertViolation(tenantId, runId, testId, b.analyserId(), rule, ev.status());
            if ("reject".equals(ev.status())) {
                rejected.add(testId);
                rejectRules.addAll(ev.rules());
            } else {
                int lifted = repo.resolve(tenantId, testId, b.analyserId(), runId);
                if (lifted > 0) record(tenantId, staffId, ip, "lab.qc_block_lifted", "lab_qc_run", runId, Map.of(), Map.of("testId", testId, "violationsResolved", lifted));
            }
            out.add(new Evaluation(testId, ev.status(), ev.rules().isEmpty() ? null : String.join(", ", ev.rules()), ev.rules()));
        }
        record(tenantId, staffId, ip, "lab.qc_run_recorded", "lab_qc_run", runId, Map.of(),
                Map.of("lotId", lot.id(), "results", b.results().size(), "rejectedTests", rejected.size()));
        if (!rejected.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("runId", runId.toString());
            if (b.analyserId() != null) data.put("analyserId", b.analyserId().toString());
            data.put("testIds", rejected.stream().map(UUID::toString).toList());
            data.put("rule", String.join(", ", rejectRules));
            events.publish(tenantId, DomainEventType.LAB_QC_RUN_REJECTED, runId, data);
        }
        return new RunRecorded(runId, out);
    }

    public void correct(UUID staffId, String ip, UUID runId, String action, String note) {
        UUID tenantId = tenantContext.current();
        if (!repo.runExists(tenantId, runId)) throw ApiException.notFound("QC run not found.");
        int n = repo.correct(tenantId, runId, action.strip(), note == null || note.isBlank() ? null : note.strip(), staffId, clock.now());
        if (n == 0) throw new ApiException(HttpStatus.CONFLICT, "qc-nothing-to-correct", "Nothing to correct", "This run has no unresolved rejection.");
        record(tenantId, staffId, ip, "lab.qc_corrective_action", "lab_qc_run", runId, Map.of(), Map.of("action", action.strip(), "violations", n));
    }

    @Transactional(readOnly = true)
    public Chart chart(UUID testId, UUID lotId, LocalDate from, LocalDate to) {
        UUID tenantId = tenantContext.current();
        repo.lot(tenantId, lotId).orElseThrow(() -> ApiException.notFound("QC lot not found."));
        LocalDate end = to == null ? clock.today(tenantId) : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end) || start.plusDays(400).isBefore(end)) throw bad("Choose a range of at most 400 days.");
        Instant a = clock.dayStart(tenantId, start), z = clock.dayStart(tenantId, end.plusDays(1));
        Map<UUID, List<Violation>> byRun = repo.violations(tenantId, testId, lotId, a, z, false).stream().collect(Collectors.groupingBy(Violation::runId));
        List<ChartPoint> points = repo.points(tenantId, testId, lotId, a, z).stream().map(p -> {
            List<Violation> v = byRun.getOrDefault(p.runId(), List.of());
            String status = v.stream().anyMatch(x -> "reject".equals(x.status())) ? "reject" : v.isEmpty() ? "accept" : "warn";
            return new ChartPoint(p.runId(), p.runAt(), p.level(), p.value(), p.z(), p.analyserId(), v.stream().map(Violation::rule).toList(), status);
        }).toList();
        return new Chart(testId, lotId, repo.targets(tenantId, lotId).stream().filter(t -> t.testId().equals(testId)).toList(), points);
    }

    @Transactional(readOnly = true)
    public List<Violation> violations(boolean openOnly) {
        return repo.violations(tenantContext.current(), null, null, null, null, openOnly);
    }

    @Transactional(readOnly = true)
    public List<SummaryLine> summary(YearMonth month) {
        UUID tenantId = tenantContext.current();
        Instant a = clock.dayStart(tenantId, month.atDay(1)), z = clock.dayStart(tenantId, month.plusMonths(1).atDay(1));
        return repo.summary(tenantId, a, z).stream().map(LabQcService::line).toList();
    }

    @Transactional(readOnly = true)
    public Pdf summaryPdf(YearMonth month) {
        List<String> lines = new ArrayList<>();
        lines.add("Monthly QC summary " + month);
        lines.add("CV% = SD / mean x 100 of the month's values; bias% = (mean - target mean) / target mean x 100.");
        lines.add("");
        List<SummaryLine> rows = summary(month);
        if (rows.isEmpty()) lines.add("No QC runs this month.");
        for (SummaryLine s : rows) {
            lines.add(s.test() + " L" + s.level() + " lot " + s.lot() + ": n=" + s.n() + " mean=" + s.mean().setScale(3, RoundingMode.HALF_UP).toPlainString()
                    + " SD=" + (s.sd() == null ? "-" : s.sd().setScale(3, RoundingMode.HALF_UP).toPlainString())
                    + " CV%=" + (s.cvPct() == null ? "-" : s.cvPct().toPlainString()) + " bias%=" + (s.biasPct() == null ? "-" : s.biasPct().toPlainString()));
        }
        return new Pdf(LabPdf.render(LabPdf.A4, lines, null), month.toString());
    }

    static SummaryLine line(SummaryRow r) {
        BigDecimal cv = r.sd() == null || r.mean().signum() == 0 ? null : r.sd().divide(r.mean().abs(), MathContext.DECIMAL64).multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal bias = r.targetMean().signum() == 0 ? null
                : r.mean().subtract(r.targetMean()).divide(r.targetMean().abs(), MathContext.DECIMAL64).multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
        return new SummaryLine(r.testName(), r.level(), r.material() + " " + r.lotNo(), r.n(), r.mean(), r.sd(), r.targetMean(), cv, bias);
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String type, UUID id, Map<String, Object> before, Map<String, Object> after) {
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, type, id, before, after);
    }
}
