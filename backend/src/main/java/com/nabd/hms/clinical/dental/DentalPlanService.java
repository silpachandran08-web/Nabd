package com.nabd.hms.clinical.dental;

import com.nabd.hms.billing.api.ApprovedEstimates;
import com.nabd.hms.billing.api.PackageRedemption;
import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.clinical.dental.DentalPlanRepository.PlanRow;
import com.nabd.hms.clinical.dental.DentalPlanRepository.StageRow;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.LabItem;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.LabWorkList;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanList;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanRequest;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.PlanView;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.StageInput;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.StageUpdate;
import com.nabd.hms.clinical.dental.dto.DentalPlanDtos.StageView;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.packages.api.PlanPackages;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.PatientSummaries;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * CLN-051 (DENT-05/06): staged plans (implant, crown, ortho, general) with lab work, built from the dentist's stages or from the items
 * of an approved FIN-030 estimate, backed by a package (bookable items) whose item is redeemed when its stage is done.
 * Runs in the caller's transaction.
 */
@Service
public class DentalPlanService {

    /** The spec's rule: an adjustment still open this many days after its planned date is "missed". NEEDS CLINICAL REVIEW (the 45). */
    static final int MISSED_AFTER_DAYS = 45;
    /** NEEDS CLINICAL REVIEW: wording of generated ortho stage and package names. */
    static final String ADJUSTMENT_NAME = "Adjustment ";
    static final String ADJUSTMENT_PACKAGE = "Braces adjustments";

    private static final Set<String> OUTSTANDING_LAB = Set.of("sent", "due_back", "remake");

    private final DentalPlanRepository repo;
    private final ApprovedEstimates estimates;
    private final PlanPackages packages;
    private final PackageRedemption redemption;
    private final PatientSummaries patients;
    private final PatientRefs refs;
    private final ClinicalReadScope scopes;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final ClinicClock clock;

    DentalPlanService(DentalPlanRepository repo, ApprovedEstimates estimates, PlanPackages packages, PackageRedemption redemption,
                      PatientSummaries patients, PatientRefs refs, ClinicalReadScope scopes, AuditService audit, ActorDirectory actors,
                      EventPublisher events, ClinicClock clock) {
        this.repo = repo;
        this.estimates = estimates;
        this.packages = packages;
        this.redemption = redemption;
        this.patients = patients;
        this.refs = refs;
        this.scopes = scopes;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.clock = clock;
    }

    /** The plan id; the same one again when the estimate already has a plan. */
    @Transactional
    public UUID create(UUID tenantId, UUID staffId, String ip, PlanRequest req) {
        if (req.estimateId() != null) {
            var existing = repo.planIdByEstimate(tenantId, req.patientId(), req.estimateId());
            if (existing.isPresent()) return existing.get();
        }
        List<StageInput> stages = stagesFor(tenantId, req);
        boolean generated = req.adjustments() != null;
        UUID packageId = req.packageInstanceId();
        List<UUID> items = List.of();
        if (generated) {
            var made = packages.createBookable(tenantId, staffId, req.patientId(), ADJUSTMENT_PACKAGE, stages.stream().map(StageInput::name).toList());
            packageId = made.instanceId();
            items = made.itemIds();
        } else if (packageId != null) {
            items = packages.itemIds(tenantId, req.patientId(), packageId);
            if (items.size() != stages.size()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "PACKAGE_MISMATCH", "Package does not match the plan",
                        "The package has " + items.size() + " session items but the plan has " + stages.size() + " stages.", Map.of("code", "PACKAGE_MISMATCH"));
            }
        }
        var id = repo.insertPlan(tenantId, req.patientId(), req.kind(), req.estimateId(), packageId, staffId);
        if (id.isEmpty()) return repo.planIdByEstimate(tenantId, req.patientId(), req.estimateId()).orElseThrow(ApiException::notFound); // lost the race to a twin request
        for (int i = 0; i < stages.size(); i++) {
            StageInput s = stages.get(i);
            repo.insertStage(tenantId, id.get(), i + 1, s.name().strip(), teeth(s.teeth()), s.plannedOn(), blankToNull(s.labPartner()), items.isEmpty() ? null : items.get(i));
        }
        record(tenantId, staffId, ip, "dental_plan.create", "dental_plan", id.get(), null,
                Map.of("kind", req.kind(), "stages", stages.size(), "estimateId", String.valueOf(req.estimateId()), "packageInstanceId", String.valueOf(packageId)));
        return id.get();
    }

    @Transactional
    public StageView updateStage(UUID tenantId, UUID staffId, String ip, UUID planId, UUID stageId, StageUpdate req) {
        PlanRow plan = repo.plan(tenantId, planId).orElseThrow(ApiException::notFound);
        StageRow cur = repo.lockStage(tenantId, planId, stageId).orElseThrow(ApiException::notFound);
        if (!"active".equals(plan.status())) throw conflict("PLAN_NOT_ACTIVE", "Plan is not active", "This plan is " + plan.status() + "; stages can no longer change.");
        String status = req.status() != null ? req.status() : cur.status();
        LocalDate actualOn = req.actualOn() != null ? req.actualOn() : cur.actualOn();
        boolean redeemed = cur.redeemed();
        if (!status.equals(cur.status())) {
            if ("done".equals(cur.status())) throw conflict("STAGE_FINAL", "Stage is already done", "A finished stage cannot be reopened; its package session is already used.");
            if (!"skipped".equals(status) && !"planned".equals(status) && repo.openBefore(tenantId, planId, cur.seq()) > 0) {
                throw conflict("STAGE_ORDER", "Earlier stages are not finished", "Finish or skip the earlier stages of this plan first.");
            }
            if ("done".equals(status)) {
                if (actualOn == null) actualOn = clock.today(tenantId);
                if (cur.itemId() != null && !redeemed) {
                    redemption.redeem(tenantId, staffId, cur.itemId());
                    redeemed = true;
                }
            }
        }
        String lab = req.labStatus() != null ? req.labStatus() : cur.labStatus();
        LocalDate due = req.dueBackOn() != null ? req.dueBackOn() : cur.dueBackOn();
        if (("sent".equals(lab) || "due_back".equals(lab)) && due == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "DUE_BACK_REQUIRED", "Due-back date needed",
                    "Enter the date the lab work is due back.", Map.of("code", "DUE_BACK_REQUIRED"));
        }
        StageRow next = new StageRow(cur.id(), planId, cur.seq(), cur.name(), cur.teeth(), cur.plannedOn(), actualOn, status, cur.labPartner(), lab, due,
                req.wireChange() != null ? blankToNull(req.wireChange()) : cur.wireChange(), cur.itemId(), redeemed);
        repo.updateStage(tenantId, next);
        if (repo.openCount(tenantId, planId) == 0) repo.setPlanStatus(tenantId, planId, "completed");
        record(tenantId, staffId, ip, "dental_plan.stage_update", "dental_plan_stage", stageId,
                Map.of("status", cur.status(), "labStatus", String.valueOf(cur.labStatus())), Map.of("status", status, "labStatus", String.valueOf(lab)));
        events.publish(tenantId, DomainEventType.SPECIALTY_DENTAL_PLAN_STAGE_CHANGED, stageId,
                Map.of("planId", planId, "stageId", stageId, "status", status, "patientRef", refs.refFor(plan.patientId())));
        return view(next, plan.kind(), clock.today(tenantId));
    }

    /** The plan's patient, 404 when the plan is not in this tenant. */
    @Transactional
    public UUID patientOf(UUID tenantId, UUID planId) {
        return repo.plan(tenantId, planId).map(PlanRow::patientId).orElseThrow(ApiException::notFound);
    }

    /** patientId null = every active-or-not plan the caller may read; status null = any. */
    @Transactional
    public PlanList plans(ReadScope scope, UUID patientId, String status) {
        UUID t = scope.tenantId();
        List<PlanRow> rows = patientId != null ? repo.plans(t, patientId, status) : scopes.permitted(scope, repo.plans(t, null, status), PlanRow::patientId);
        Map<UUID, List<StageRow>> byPlan = repo.stages(t, rows.stream().map(PlanRow::id).toList()).stream().collect(Collectors.groupingBy(StageRow::planId));
        LocalDate today = clock.today(t);
        return new PlanList(rows.stream().map(p -> new PlanView(p.id(), p.patientId(), p.kind(), p.status(), p.estimateId(), p.packageInstanceId(),
                byPlan.getOrDefault(p.id(), List.of()).stream().map(s -> view(s, p.kind(), today)).toList())).toList());
    }

    /** which = due | overdue | null (both). Lab work not yet received on active plans, for patients the caller may read. */
    @Transactional
    public LabWorkList labWork(ReadScope scope, String which) {
        UUID t = scope.tenantId();
        LocalDate today = clock.today(t);
        var rows = scopes.permitted(scope, repo.labWork(t, today, which), DentalPlanRepository.LabRow::patientId);
        Map<UUID, String> names = new HashMap<>();
        rows.forEach(r -> names.computeIfAbsent(r.patientId(), id -> patients.find(id).map(PatientSummaries.Summary::name).orElse("")));
        return new LabWorkList(rows.stream().map(r -> new LabItem(r.planId(), r.stageId(), r.patientId(), names.get(r.patientId()), r.stageName(), r.teeth(),
                r.labPartner(), r.labStatus(), r.dueBackOn(), r.dueBackOn().isBefore(today))).toList());
    }

    private List<StageInput> stagesFor(UUID tenantId, PlanRequest req) {
        List<StageInput> given = req.stages() == null ? List.of() : req.stages();
        List<StageInput> out;
        if (req.adjustments() != null) {
            if (!"ortho".equals(req.kind()) || !given.isEmpty() || req.estimateId() != null || req.packageInstanceId() != null) {
                throw bad("adjustments-invalid", "Adjustments only apply to a braces plan with no stages, estimate or package of its own.");
            }
            out = IntStream.rangeClosed(1, req.adjustments()).mapToObj(n -> new StageInput(ADJUSTMENT_NAME + n, List.of(),
                    req.startOn() == null ? null : req.startOn().plusMonths(n - 1), null)).toList();
        } else if (req.estimateId() != null) {
            var approved = estimates.approved(tenantId, req.estimateId()).orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "ESTIMATE_NOT_APPROVED", "Estimate not approved", "The estimate has no approved items yet.", Map.of("code", "ESTIMATE_NOT_APPROVED")));
            if (!approved.patientId().equals(req.patientId())) throw ApiException.notFound();
            // shortcut: an item description longer than a stage name is cut, not rejected; upgrade when estimate items get a short name
            out = !given.isEmpty() ? given : approved.itemDescriptions().stream()
                    .map(d -> new StageInput(d.length() > 120 ? d.substring(0, 120) : d, List.of(), null, null)).toList();
        } else {
            out = given;
        }
        if (out.isEmpty()) throw bad("stages-required", "A plan needs at least one stage.");
        return out;
    }

    private StageView view(StageRow s, String kind, LocalDate today) {
        boolean open = "planned".equals(s.status()) || "in_progress".equals(s.status());
        boolean missed = "ortho".equals(kind) && open && s.plannedOn() != null && s.plannedOn().plusDays(MISSED_AFTER_DAYS).isBefore(today);
        boolean overdue = s.labStatus() != null && OUTSTANDING_LAB.contains(s.labStatus()) && s.dueBackOn() != null && s.dueBackOn().isBefore(today);
        return new StageView(s.id(), s.seq(), s.name(), s.teeth(), s.plannedOn(), s.actualOn(), s.status(), s.labPartner(), s.labStatus(), s.dueBackOn(),
                s.wireChange(), s.itemId(), s.redeemed(), missed, overdue);
    }

    private static List<Integer> teeth(List<Integer> in) {
        if (in == null) return List.of();
        if (in.stream().anyMatch(n -> n == null || !DentalCaseService.validFdi(n))) {
            throw bad("invalid-tooth", "Tooth numbers are FDI two-digit codes (11-18, 21-28, 31-38, 41-48).");
        }
        return new ArrayList<>(in.stream().distinct().sorted().toList());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static ApiException bad(String code, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "Check the plan", detail);
    }

    private static ApiException conflict(String code, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, code, title, detail, Map.of("code", code));
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String entity, UUID entityId, Object before, Object after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, action, entity, entityId, before, after);
    }
}
