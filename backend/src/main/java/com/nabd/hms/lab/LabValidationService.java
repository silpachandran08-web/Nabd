package com.nabd.hms.lab;

import com.nabd.hms.auth.api.SecondSignOff;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.lab.LabResultRepository.ResultRow;
import com.nabd.hms.lab.LabResultService.Reflagged;
import com.nabd.hms.lab.LabValidationDtos.AmendmentRequest;
import com.nabd.hms.lab.LabValidationDtos.Amended;
import com.nabd.hms.lab.LabValidationDtos.Queue;
import com.nabd.hms.lab.LabValidationDtos.QueueResult;
import com.nabd.hms.lab.LabValidationDtos.QueueSample;
import com.nabd.hms.lab.LabValidationDtos.Validated;
import com.nabd.hms.lab.LabValidationDtos.ValidationRequest;
import com.nabd.hms.lab.LabValidationRepository.Pending;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-048: the pathologist's validation. Validating a sample's entered results needs lab:validate and the validator's own PIN (the
 * signature), is blocked by a rejected QC run (PHL-054) and, unless the lab runs in single-person mode, by the validator having entered
 * a result. Validation releases the results at once (the release step of the spec's "core.lab (release)" consumer, done in the same
 * transaction). A released result is amended only as a new version with a reason; every version stays in lab_result_versions.
 */
@Service
@Transactional
public class LabValidationService {

    static final String PERMISSION = "lab:validate";

    private final LabValidationRepository repo;
    private final LabResultRepository results;
    private final LabResultService resultService;
    private final LabCollectionRepository samples;
    private final LabOrderRepository orders;
    private final LabQcGate qc;
    private final SecondSignOff signOff;
    private final TenantContext tenantContext;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final LabReportService reports;
    private final LabCriticalService criticals;

    LabValidationService(LabValidationRepository repo, LabResultRepository results, LabResultService resultService, LabCollectionRepository samples,
                         LabOrderRepository orders, LabQcGate qc, SecondSignOff signOff, TenantContext tenantContext, ActorDirectory actors,
                         AuditService audit, EventPublisher events, LabReportService reports, LabCriticalService criticals) {
        this.repo = repo;
        this.results = results;
        this.resultService = resultService;
        this.samples = samples;
        this.orders = orders;
        this.qc = qc;
        this.signOff = signOff;
        this.tenantContext = tenantContext;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.reports = reports;
        this.criticals = criticals;
    }

    @Transactional(readOnly = true)
    public Queue queue(UUID staffId, boolean released) {
        UUID tenantId = tenantContext.current();
        List<Pending> rows = released ? repo.released(tenantId) : repo.entered(tenantId, null);
        Map<UUID, String> qcStatus = qc.status(tenantId, rows.stream().map(Pending::testId).distinct().toList());
        Map<UUID, List<Pending>> bySample = new LinkedHashMap<>();
        rows.forEach(p -> bySample.computeIfAbsent(p.sampleId(), k -> new ArrayList<>()).add(p));
        List<QueueSample> out = new ArrayList<>();
        for (List<Pending> ps : bySample.values()) {
            Pending f = ps.get(0);
            out.add(new QueueSample(f.sampleId(), f.accession(), f.orderId(), f.patientId(), f.priority(), f.collectedAt(), ps.stream()
                    .map(p -> new QueueResult(p.id(), p.testCode(), p.testName(), p.value(), p.valueText(), p.unit(), p.flag(), p.deltaFlag(),
                            p.calculated(), p.comment(), qcStatus.getOrDefault(p.testId(), LabQcGate.NONE), staffId.equals(p.enteredBy()), p.status()))
                    .toList()));
        }
        return new Queue(out, repo.singlePerson(tenantId));
    }

    public Validated validate(UUID staffId, String ip, UUID sampleId, ValidationRequest req) {
        UUID tenantId = tenantContext.current();
        SampleRow sample = samples.findById(tenantId, sampleId).orElseThrow(() -> ApiException.notFound("Sample not found."));
        // the order lock makes a validation wait for a result save of the same sample (and the other way round)
        orders.find(tenantId, sample.orderId(), true).orElseThrow(() -> ApiException.notFound("Order not found."));
        Map<UUID, Pending> entered = new LinkedHashMap<>();
        repo.entered(tenantId, sampleId).forEach(p -> entered.put(p.id(), p));
        Set<UUID> ids = new LinkedHashSet<>(req.resultIds());
        for (UUID id : ids) {
            if (!entered.containsKey(id)) {
                throw new ApiException(HttpStatus.CONFLICT, "not-awaiting-validation", "Not awaiting validation",
                        "Result " + id + " is not an entered result of this sample.");
            }
        }
        List<Pending> chosen = ids.stream().map(entered::get).toList();
        Map<UUID, String> qcStatus = qc.status(tenantId, chosen.stream().map(Pending::testId).distinct().toList());
        for (Pending p : chosen) {
            if (LabQcGate.FAILED.equals(qcStatus.get(p.testId()))) {
                throw new ApiException(HttpStatus.CONFLICT, "qc-failed", "QC failed", "QC failed for analyte " + p.testName() + ". Resolve the QC run first.");
            }
        }
        boolean self = chosen.stream().anyMatch(p -> staffId.equals(p.enteredBy()));
        if (self && !repo.singlePerson(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "same-user-validation", "Same user",
                    "A result must be validated by someone other than the person who entered it.");
        }
        signature(staffId, req.pin());

        chosen.forEach(p -> repo.release(tenantId, p.id(), staffId));
        repo.releaseItems(tenantId, sample.orderId(), chosen.stream().map(Pending::orderItemId).toList());
        List<String> resultIds = chosen.stream().map(p -> p.id().toString()).toList();
        boolean critical = chosen.stream().anyMatch(p -> "C".equals(p.flag()) || "HH".equals(p.flag()) || "LL".equals(p.flag()));
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("orderId", sample.orderId());
        after.put("resultIds", resultIds);
        after.put("critical", critical);
        after.put("selfValidated", self);
        if (blank(req.comment()) != null) after.put("comment", blank(req.comment()));
        record(tenantId, staffId, ip, "lab.results_validated", "lab_sample", sampleId, Map.of(), after);
        events.publish(tenantId, DomainEventType.LAB_RESULT_VALIDATED, sampleId, Map.of("orderId", sample.orderId().toString(),
                "sampleId", sampleId.toString(), "resultIds", resultIds, "critical", critical));
        chosen.stream().filter(p -> LabCriticalService.isCritical(p.flag())).forEach(p -> criticals.raise(staffId, ip, p.id(), p.orderId(), p.patientId()));
        if (orders.find(tenantId, sample.orderId(), false).map(o -> "released".equals(o.status())).orElse(false)) {
            reports.onOrderReleased(staffId, ip, sample.orderId());
        }
        return new Validated(List.copyOf(ids), self);
    }

    public Amended amend(UUID staffId, String ip, UUID resultId, AmendmentRequest req) {
        UUID tenantId = tenantContext.current();
        ResultRow r = results.find(tenantId, resultId).orElseThrow(() -> ApiException.notFound("Result not found."));
        SampleRow sample = samples.findById(tenantId, r.sampleId()).orElseThrow(() -> ApiException.notFound("Sample not found."));
        orders.find(tenantId, sample.orderId(), true).orElseThrow(() -> ApiException.notFound("Order not found."));
        r = results.find(tenantId, resultId).orElseThrow(); // re-read under the order lock
        if (!Set.of("released", "amended").contains(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-released", "Not released",
                    "Only a released result can be amended; correct an entered result on the entry screen.");
        }
        if (LabQcGate.FAILED.equals(qc.status(tenantId, List.of(r.testId())).get(r.testId()))) { // PHL-054: same rule as release
            throw new ApiException(HttpStatus.CONFLICT, "qc-failed", "QC failed", "QC failed for this analyte. Resolve the QC run first.");
        }
        String text = blank(req.valueText());
        if (req.value() == null && text == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Enter the corrected value.");
        }
        signature(staffId, req.pin());

        Reflagged f = resultService.reflag(tenantId, r.patientId(), sample.collectedAt(), r.testId(), req.value());
        int version = repo.amend(tenantId, r.id(), req.value(), text, f.flag(), f.rangeVersion(), req.reason().strip(), staffId);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("version", r.version());
        before.put("flag", r.flag());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("version", version);
        after.put("flag", f.flag());
        after.put("reason", req.reason().strip());
        record(tenantId, staffId, ip, "lab.result_amended", "lab_result", r.id(), before, after);
        // "resultVersion", not "version": the outbox trigger owns data.version (V1550)
        events.publish(tenantId, DomainEventType.LAB_RESULT_AMENDED, r.id(), Map.of("orderId", sample.orderId().toString(),
                "resultId", r.id().toString(), "resultVersion", version));
        criticals.supersede(staffId, ip, r.id());
        if (LabCriticalService.isCritical(f.flag())) criticals.raise(staffId, ip, r.id(), sample.orderId(), r.patientId());
        reports.onOrderReleased(staffId, ip, sample.orderId());
        return new Amended(r.id(), version, f.flag());
    }

    /** The step-up: the caller's own PIN, checked with the lockout of the sign-in PIN. */
    private void signature(UUID staffId, String pin) {
        switch (signOff.confirm(staffId, pin, PERMISSION).outcome()) {
            case CONFIRMED -> {
            }
            case NOT_PERMITTED -> throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Not permitted", "Your account cannot validate lab results.");
            case WRONG_PIN -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "pin-invalid", "PIN not accepted",
                    "Your PIN was not accepted. Nothing was changed.");
        }
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String type, UUID id, Map<String, Object> before, Map<String, Object> after) {
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, type, id, before, after);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
