package com.nabd.hms.lab;

import com.nabd.hms.clinical.api.SensitivityLabels;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.lab.LabOrderRepository.ItemRow;
import com.nabd.hms.lab.LabOrderRepository.OrderRow;
import com.nabd.hms.lab.LabRangeDtos.RangeBand;
import com.nabd.hms.lab.LabRangeDtos.RangeSet;
import com.nabd.hms.lab.LabRangeService.Flagged;
import com.nabd.hms.lab.LabResultDtos.Current;
import com.nabd.hms.lab.LabResultDtos.Detail;
import com.nabd.hms.lab.LabResultDtos.Entry;
import com.nabd.hms.lab.LabResultDtos.Point;
import com.nabd.hms.lab.LabResultDtos.ResultsRequest;
import com.nabd.hms.lab.LabResultDtos.ResultsSaved;
import com.nabd.hms.lab.LabResultDtos.Row;
import com.nabd.hms.lab.LabResultDtos.Rules;
import com.nabd.hms.lab.LabResultDtos.Saved;
import com.nabd.hms.lab.LabResultDtos.Sheet;
import com.nabd.hms.lab.LabResultRepository.HistoryRow;
import com.nabd.hms.lab.LabResultRepository.ResultRow;
import com.nabd.hms.lab.LabResultRepository.TestRule;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.patient.api.PatientDemographics.Demographics;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-047: result entry. One save flags every value against the test's reference range (PHL-042), runs the delta check against the
 * patient's last result inside the test's window, requires a comment beyond the measurable range, and computes the calculated tests
 * (LDL, eGFR, A/G) from the entered ones. Validation and release (PHL-048) move a result on from 'entered'; until then only the lab sees it.
 * NEEDS LAB REVIEW: the formulas, the LOINC mapping of their inputs and every limit are for the lab director to confirm.
 */
@Service
@Transactional
public class LabResultService {

    private static final int HISTORY = 6;

    private final LabResultRepository results;
    private final LabCollectionRepository samples;
    private final LabOrderRepository orders;
    private final LabRangeService ranges;
    private final PatientDemographics demographics;
    private final ClinicClock clock;
    private final TenantContext tenantContext;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final SensitivityLabels labeler;

    LabResultService(LabResultRepository results, LabCollectionRepository samples, LabOrderRepository orders, LabRangeService ranges,
                     PatientDemographics demographics, ClinicClock clock, TenantContext tenantContext, ActorDirectory actors, AuditService audit,
                     EventPublisher events, SensitivityLabels labeler) {
        this.labeler = labeler;
        this.results = results;
        this.samples = samples;
        this.orders = orders;
        this.ranges = ranges;
        this.demographics = demographics;
        this.clock = clock;
        this.tenantContext = tenantContext;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
    }

    /** Sex (M, F or null) and age of the patient on the sample date; both null when the register has no such patient. */
    private record Who(String sex, Integer ageDays, Integer ageYears) {
    }

    private Who who(UUID tenantId, UUID patientId, Instant on) {
        Demographics d = demographics.find(patientId).orElse(null);
        if (d == null) return new Who(null, null, null);
        String sex = LabRangeEvaluator.sexOf(d.gender());
        if (d.dob() == null) return new Who(sex, null, null);
        LocalDate day = clock.clinicDate(tenantId, on);
        return new Who(sex, (int) ChronoUnit.DAYS.between(d.dob(), day), Period.between(d.dob(), day).getYears());
    }

    /** PHL-048: the flag and range version an amended value gets, exactly as a save would set them. */
    record Reflagged(String flag, int rangeVersion) {
    }

    Reflagged reflag(UUID tenantId, UUID patientId, Instant collectedAt, UUID testId, BigDecimal value) {
        if (value == null) return new Reflagged(null, 0);
        Who w = who(tenantId, patientId, collectedAt);
        Flagged f = ranges.flag(testId, w.sex(), w.ageDays(), value);
        return new Reflagged(LabResultRules.flagCode(f.evaluation().flag()), f.version());
    }

    private static ApiException conflict(String slug, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, title, detail);
    }

    private static ApiException unprocessable(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, slug, title, detail, Map.of("code", code));
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    @Transactional
    public ResultsSaved save(UUID staffId, String ip, UUID sampleId, ResultsRequest req) {
        UUID tenantId = tenantContext.current();
        SampleRow sample = samples.findById(tenantId, sampleId).orElseThrow(() -> ApiException.notFound("Sample not found."));
        // the order lock makes two saves of one sample take turns
        OrderRow order = orders.find(tenantId, sample.orderId(), true).orElseThrow(() -> ApiException.notFound("Order not found."));
        if ("cancelled".equals(order.status())) throw conflict("already-cancelled", "Order cancelled", "Results cannot be entered for a cancelled order.");
        if ("rejected".equals(sample.status()) || "disposed".equals(sample.status())) {
            throw conflict("sample-not-usable", "Sample not usable", "Results cannot be entered for a " + sample.status() + " sample.");
        }

        Set<UUID> inSample = new HashSet<>(results.sampleItemIds(tenantId, sampleId));
        Map<UUID, ItemRow> items = new LinkedHashMap<>();
        orders.items(tenantId, List.of(order.id())).forEach(i -> items.put(i.id(), i));
        Set<UUID> seen = new HashSet<>();
        for (Entry e : req.results()) {
            if (!inSample.contains(e.orderItemId())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Order item " + e.orderItemId() + " is not on this sample.");
            }
            if (!seen.add(e.orderItemId())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Order item " + e.orderItemId() + " is entered twice.");
            }
        }
        Map<UUID, TestRule> tests = new HashMap<>();
        results.tests(tenantId, items.values().stream().map(ItemRow::testId).distinct().toList()).forEach(t -> tests.put(t.id(), t));

        Who who = who(tenantId, order.patientId(), sample.collectedAt());
        Instant now = clock.now();
        Map<UUID, ResultRow> live = new HashMap<>();
        results.liveOfOrder(tenantId, order.id()).forEach(r -> live.put(r.orderItemId(), r));
        Set<UUID> testIds = new HashSet<>();
        inSample.forEach(i -> testIds.add(items.get(i).testId()));
        Map<UUID, List<HistoryRow>> history = new HashMap<>();
        results.history(tenantId, order.patientId(), testIds, items.keySet(), HISTORY, false)
                .forEach(h -> history.computeIfAbsent(h.testId(), k -> new ArrayList<>()).add(h));

        Map<UUID, Saved> saved = new LinkedHashMap<>();
        List<UUID> changed = new ArrayList<>();
        for (Entry e : req.results()) {
            ItemRow item = items.get(e.orderItemId());
            TestRule t = tests.get(item.testId());
            if ("cancelled".equals(item.status())) throw conflict("already-cancelled", "Test cancelled", "This test was cancelled.");
            if (t.calculation() != null) {
                throw unprocessable("calculated-result", "CALCULATED_RESULT", "Calculated result", t.name() + " is calculated from other results and cannot be typed.");
            }
            ResultRow cur = live.get(item.id());
            if (cur != null && !"entered".equals(cur.status())) {
                throw conflict("already-validated", "Already validated", t.name() + " has been " + cur.status() + " and can no longer be changed here.");
            }
            BigDecimal value = e.value();
            String text = blank(e.valueText()), comment = blank(e.comment());
            if (value == null && text == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Enter a value for " + t.name() + ".");
            }
            if (value != null && LabResultRules.outsideMeasurable(value, t.measurableLow(), t.measurableHigh()) && comment == null) {
                throw unprocessable("comment-required", "COMMENT_REQUIRED", "Comment required",
                        t.name() + " is outside the measurable range: add a comment (for example '>500, diluted').");
            }
            ResultRow row = store(tenantId, staffId, sample, order, cur, item.id(), t, value, text, comment, false, who, now, history, changed);
            live.put(item.id(), row);
            saved.put(item.id(), saved(row));
        }

        // calculated tests of this sample, from the order's live results (matched by LOINC)
        for (UUID itemId : inSample) {
            ItemRow item = items.get(itemId);
            TestRule t = tests.get(item.testId());
            if (t.calculation() == null || "cancelled".equals(item.status())) continue;
            ResultRow cur = live.get(itemId);
            if (cur != null && !"entered".equals(cur.status())) continue;
            Map<String, LabResultRules.Input> in = new HashMap<>();
            for (String loinc : LabResultRules.INPUTS.getOrDefault(t.calculation(), List.of())) {
                for (ItemRow other : items.values()) {
                    TestRule ot = tests.get(other.testId());
                    ResultRow r = live.get(other.id());
                    if (loinc.equals(ot.loinc()) && r != null && r.value() != null && !other.id().equals(itemId)) {
                        in.put(loinc, new LabResultRules.Input(r.value(), ot.unit()));
                    }
                }
            }
            var value = LabResultRules.compute(t.calculation(), in, who.sex(), who.ageYears(), t.decimals() == null ? 2 : t.decimals());
            if (value.isPresent()) {
                ResultRow row = store(tenantId, staffId, sample, order, cur, itemId, t, value.get(), null, null, true, who, now, history, changed);
                live.put(itemId, row);
                saved.put(itemId, saved(row));
            } else if (cur != null) {
                results.cancel(tenantId, cur.id());
                live.remove(itemId);
                changed.add(cur.id());
            }
        }

        if (!changed.isEmpty()) {
            advanceStatus(tenantId, order, items, live);
            String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
            audit.record(tenantId, "staff", staffId, a[0], a[1], ip, "lab.results_entered", "lab_sample", sampleId, Map.of(),
                    Map.of("orderId", order.id(), "resultIds", changed.stream().map(UUID::toString).toList()));
            events.publish(tenantId, DomainEventType.LAB_RESULT_ENTERED, sampleId, Map.of("orderId", order.id().toString(),
                    "sampleId", sampleId.toString(), "resultIds", changed.stream().map(UUID::toString).toList()));
        }
        return new ResultsSaved(List.copyOf(saved.values()));
    }

    /** Flags, delta-checks and writes one result; an identical value saved again writes nothing. */
    private ResultRow store(UUID tenantId, UUID staffId, SampleRow sample, OrderRow order, ResultRow cur, UUID itemId, TestRule t, BigDecimal value, String text,
                            String comment, boolean calculated, Who who, Instant now, Map<UUID, List<HistoryRow>> history, List<UUID> changed) {
        String flag = null;
        int version = 0;
        boolean delta = false;
        if (value != null) {
            Flagged f = ranges.flag(t.id(), who.sex(), who.ageDays(), value);
            flag = LabResultRules.flagCode(f.evaluation().flag());
            version = f.version();
            delta = deltaFails(t, value, history.getOrDefault(t.id(), List.of()), now);
        }
        if (cur != null && same(cur, value, text, comment, flag, delta, version)) return cur;
        UUID id;
        if (cur == null) {
            id = results.insert(tenantId, itemId, sample.id(), t.id(), order.patientId(), value, text, t.unit(), comment, flag, delta, version, calculated, staffId);
            labeler.label(tenantId, "lab-results", id); // IDC-028: the ordering visit's department floor
        } else {
            id = cur.id();
            results.update(tenantId, id, value, text, comment, flag, delta, version, staffId);
        }
        changed.add(id);
        return new ResultRow(id, itemId, sample.id(), t.id(), order.patientId(), value, text, t.unit(), comment, flag, delta, version, calculated, "entered",
                cur == null ? 1 : cur.version() + 1);
    }

    private static boolean same(ResultRow c, BigDecimal value, String text, String comment, String flag, boolean delta, int version) {
        return (c.value() == null ? value == null : value != null && c.value().compareTo(value) == 0)
                && java.util.Objects.equals(c.valueText(), text) && java.util.Objects.equals(c.comment(), comment)
                && java.util.Objects.equals(c.flag(), flag) && c.deltaFlag() == delta && c.rangeVersion() == version;
    }

    /** The newest earlier numeric result inside the test's window is the one to compare with. */
    private static boolean deltaFails(TestRule t, BigDecimal value, List<HistoryRow> earlier, Instant now) {
        if (t.deltaDays() == null || (t.deltaAbs() == null && t.deltaPct() == null)) return false;
        Instant from = now.minus(t.deltaDays(), ChronoUnit.DAYS);
        return earlier.stream().filter(h -> h.value() != null && !h.at().isBefore(from)).findFirst()
                .map(h -> LabResultRules.deltaFails(value, h.value(), t.deltaAbs(), t.deltaPct())).orElse(false);
    }

    private static Saved saved(ResultRow r) {
        return new Saved(r.id(), r.orderItemId(), r.value(), r.valueText(), r.flag(), r.deltaFlag(), r.calculated(), r.rangeVersion());
    }

    /** Items with a live result are resulted; the order follows (a validated or released order is left alone by the repository). */
    private void advanceStatus(UUID tenantId, OrderRow order, Map<UUID, ItemRow> items, Map<UUID, ResultRow> live) {
        int open = 0, done = 0;
        for (ItemRow i : items.values()) {
            if ("cancelled".equals(i.status())) continue;
            open++;
            boolean has = live.containsKey(i.id());
            if (has) done++;
            if (has && !"resulted".equals(i.status()) && !Set.of("validated", "released").contains(i.status())) results.setItemStatus(tenantId, i.id(), "resulted");
            if (!has && "resulted".equals(i.status())) results.setItemStatus(tenantId, i.id(), "collected");
        }
        String status = open > 0 && done == open ? "resulted" : done > 0 ? "partially_resulted"
                : Set.of("partially_resulted", "resulted").contains(order.status()) ? "collected" : null;
        if (status != null && !status.equals(order.status())) results.setOrderStatus(tenantId, order.id(), status);
    }

    /** The entry grid of one sample, found by id or accession. */
    @Transactional(readOnly = true)
    public Sheet sheet(String ref) {
        UUID tenantId = tenantContext.current();
        SampleRow sample = (isUuid(ref) ? samples.findById(tenantId, UUID.fromString(ref)) : samples.findByAccession(tenantId, ref))
                .orElseThrow(() -> ApiException.notFound("Sample not found."));
        OrderRow order = orders.find(tenantId, sample.orderId(), false).orElseThrow(() -> ApiException.notFound("Order not found."));
        List<UUID> inSample = results.sampleItemIds(tenantId, sample.id());
        Map<UUID, ItemRow> items = new LinkedHashMap<>();
        orders.items(tenantId, List.of(order.id())).forEach(i -> items.put(i.id(), i));
        Map<UUID, TestRule> tests = new HashMap<>();
        results.tests(tenantId, items.values().stream().map(ItemRow::testId).distinct().toList()).forEach(t -> tests.put(t.id(), t));
        Who who = who(tenantId, order.patientId(), sample.collectedAt());
        Map<UUID, ResultRow> live = new HashMap<>();
        results.liveOfOrder(tenantId, order.id()).forEach(r -> live.put(r.orderItemId(), r));
        List<UUID> testIds = inSample.stream().map(i -> items.get(i).testId()).distinct().toList();
        Map<UUID, List<Point>> history = new HashMap<>();
        results.history(tenantId, order.patientId(), testIds, items.keySet(), HISTORY, false)
                .forEach(h -> history.computeIfAbsent(h.testId(), k -> new ArrayList<>()).add(new Point(h.value(), h.valueText(), h.flag(), h.at())));
        List<Row> rows = new ArrayList<>();
        for (UUID itemId : inSample) {
            ItemRow item = items.get(itemId);
            if ("cancelled".equals(item.status())) continue;
            TestRule t = tests.get(item.testId());
            RangeSet set = ranges.ranges(t.id(), null);
            ResultRow r = live.get(itemId);
            Current cur = r == null ? null : new Current(r.id(), r.value(), r.valueText(), r.flag(), r.deltaFlag(), r.calculated(), r.status(), r.comment());
            rows.add(new Row(itemId, t.id(), t.code(), t.name(), t.unit(), t.decimals(), t.calculation(), t.measurableLow(), t.measurableHigh(), t.deltaAbs(),
                    t.deltaPct(), t.deltaDays(), band(set, who), set.version(), cur, history.getOrDefault(t.id(), List.of())));
        }
        return new Sheet(sample.id(), sample.accession(), sample.status(), order.id(), order.patientId(), rows);
    }

    private static RangeBand band(RangeSet set, Who who) {
        return LabRangeEvaluator.resolve(set.ranges(), who.sex(), who.ageDays()).orElse(null);
    }

    private static boolean isUuid(String s) {
        try {
            UUID.fromString(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * One result. allStatuses: the lab (lab:result) sees it from entry on; everyone else only once it is released (or amended): an entered
     * or validated result is 404 for them, as if it did not exist.
     */
    @Transactional(readOnly = true)
    public Detail detail(UUID id, boolean allStatuses) {
        UUID tenantId = tenantContext.current();
        ResultRow r = results.find(tenantId, id).orElseThrow(() -> ApiException.notFound("Result not found."));
        if (!allStatuses && !Set.of("released", "amended").contains(r.status())) throw ApiException.notFound("Result not found.");
        SampleRow sample = samples.findById(tenantId, r.sampleId()).orElseThrow(() -> ApiException.notFound("Sample not found."));
        TestRule t = results.tests(tenantId, List.of(r.testId())).get(0);
        RangeSet set = ranges.ranges(t.id(), r.rangeVersion() == 0 ? null : r.rangeVersion());
        List<Point> history = results.history(tenantId, r.patientId(), List.of(t.id()), List.of(r.orderItemId()), HISTORY, !allStatuses).stream()
                .map(h -> new Point(h.value(), h.valueText(), h.flag(), h.at())).toList();
        return new Detail(r.id(), r.orderItemId(), r.patientId(), t.id(), t.code(), t.name(), r.unit(), r.value(), r.valueText(), r.flag(), r.deltaFlag(),
                r.calculated(), r.status(), r.comment(), band(set, who(tenantId, r.patientId(), sample.collectedAt())), r.rangeVersion(), history);
    }

    @Transactional
    public Rules saveRules(UUID staffId, String ip, UUID testId, Rules req) {
        UUID tenantId = tenantContext.current();
        if (results.tests(tenantId, List.of(testId)).isEmpty()) throw ApiException.notFound("Lab test not found.");
        if (req.measurableLow() != null && req.measurableHigh() != null && req.measurableLow().compareTo(req.measurableHigh()) >= 0) {
            throw unprocessable("invalid-limits", "INVALID_LIMITS", "Limits not valid", "The measurable low limit must be below the high limit.");
        }
        if ((req.deltaLimitAbs() != null || req.deltaLimitPct() != null) != (req.deltaWindowDays() != null)) {
            throw unprocessable("invalid-limits", "INVALID_LIMITS", "Limits not valid", "A delta limit needs a window in days, and a window needs a delta limit.");
        }
        results.saveRules(tenantId, testId, req);
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, "lab.result_rules_changed", "lab_test", testId, Map.of(), Map.of("calculation", String.valueOf(req.calculation())));
        return req;
    }
}
