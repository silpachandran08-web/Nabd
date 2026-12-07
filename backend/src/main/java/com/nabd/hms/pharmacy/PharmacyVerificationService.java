package com.nabd.hms.pharmacy;

import com.nabd.hms.clinical.api.DispenseSafety;
import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.dto.VerificationDtos;
import com.nabd.hms.shared.persistence.PrimaryOnly;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-017: the pharmacist's verification before an in-house dispense, a hard gate. The safety rules are the prescriber's (RxSafetyService
 * through the DispenseSafety port) run on the items about to be dispensed, so a substitution is checked as what it is. A line with an alert
 * that needs a decision can only be overridden with a reason or refused; every decision is a row (the hazard-log evidence) and an audit
 * event. The dispense then refuses unless the latest open verification of the entry covers each dispensed (line, item), re-checks the alerts
 * at that moment, and uses the verification up (single use), so a later fill needs a fresh verification.
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
@Service
@Transactional
public class PharmacyVerificationService {

    private final PharmacyWorklistRepository entries;
    private final PharmacyVerificationRepository repo;
    private final PharmacyRepository items;
    private final SignedRxLines rx;
    private final DispenseSafety safety;
    private final TenantContext tenant;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;

    PharmacyVerificationService(PharmacyWorklistRepository entries, PharmacyVerificationRepository repo, PharmacyRepository items, SignedRxLines rx,
                                DispenseSafety safety, TenantContext tenant, EventPublisher events, AuditService audit, ActorDirectory actors) {
        this.entries = entries;
        this.repo = repo;
        this.items = items;
        this.rx = rx;
        this.safety = safety;
        this.tenant = tenant;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
    }

    /** What the pharmacist sees before deciding: the alerts of the items about to be dispensed. Writes nothing. */
    public VerificationDtos.Check check(UUID entryId, VerificationDtos.CheckRequest req) {
        Ctx c = load(entryId);
        return new VerificationDtos.Check(alerts(c, req.lines().stream().map(l -> new Pair(l.lineRef(), l.itemId())).toList()));
    }

    public VerificationDtos.Result verify(UUID entryId, UUID staffId, String ip, VerificationDtos.Request req) {
        UUID t = tenant.current();
        Ctx c = load(entryId);
        Set<UUID> seen = new HashSet<>();
        List<Pair> toCheck = new ArrayList<>();
        for (VerificationDtos.LineDecision d : req.lineDecisions()) {
            if (!seen.add(d.lineRef())) {
                throw invalid("Each line can be decided once.");
            }
            if (!"refuse".equals(d.decision()) && d.itemId() == null) {
                throw invalid("Choose the item being dispensed for every line that is not refused.");
            }
            if (!"ok".equals(d.decision()) && (d.reason() == null || d.reason().isBlank())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "override".equals(d.decision()) ? "override-reason-required" : "refuse-reason-required",
                        "Reason required", "override".equals(d.decision()) ? "Dispensing past a safety alert needs a reason." : "Refusing a line needs a reason.");
            }
            if (d.itemId() != null) {
                toCheck.add(new Pair(d.lineRef(), d.itemId()));
            }
        }
        List<VerificationDtos.Alert> alerts = alerts(c, toCheck);
        Map<UUID, List<VerificationDtos.Alert>> needing = new LinkedHashMap<>();
        alerts.stream().filter(VerificationDtos.Alert::requiresDecision).forEach(a -> needing.computeIfAbsent(a.lineRef(), k -> new ArrayList<>()).add(a));
        for (VerificationDtos.LineDecision d : req.lineDecisions()) {
            if ("ok".equals(d.decision()) && needing.containsKey(d.lineRef())) { // an alert is never waved through
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "override-reason-required", "Reason required",
                        "This line has a safety alert: override it with a reason, or refuse the line.");
            }
        }
        PharmacyVerificationRepository.Header h = repo.insert(t, entryId, staffId);
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound("The staff member was not found."));
        int overrides = 0;
        int refusals = 0;
        for (VerificationDtos.LineDecision d : req.lineDecisions()) {
            String reason = d.reason() == null || d.reason().isBlank() ? null : d.reason().trim();
            List<VerificationDtos.Alert> mine = needing.getOrDefault(d.lineRef(), List.of());
            if (mine.isEmpty()) {
                repo.insertDecision(t, h.id(), entryId, d.lineRef(), d.itemId(), null, d.decision(), reason, staffId);
            } else {
                for (VerificationDtos.Alert a : mine) {
                    repo.insertDecision(t, h.id(), entryId, d.lineRef(), d.itemId(), a.code(), d.decision(), reason, staffId);
                }
            }
            if ("override".equals(d.decision())) {
                overrides++;
                audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.verification.override", "worklist_entry", entryId, null,
                        Map.of("verificationId", h.id(), "lineRef", d.lineRef(), "itemId", d.itemId(), "alertCodes", mine.stream().map(VerificationDtos.Alert::code).toList()));
            } else if ("refuse".equals(d.decision())) {
                refusals++;
                audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.verification.refused", "worklist_entry", entryId, null,
                        Map.of("verificationId", h.id(), "lineRef", d.lineRef(), "alertCodes", mine.stream().map(VerificationDtos.Alert::code).toList()));
                // ids and a code only: the prescriber reads the pharmacist's reason in the app, nothing clinical leaves over an external channel
                events.publish(t, DomainEventType.PHARMACY_VERIFICATION_LINE_REFUSED, entryId, Map.of("prescriptionId", c.signed.prescriptionId(),
                        "prescriberId", c.signed.doctorId(), "reasonCode", mine.isEmpty() ? "pharmacist_refused" : mine.get(0).kind()));
            }
        }
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.verification.recorded", "worklist_entry", entryId, null,
                Map.of("verificationId", h.id(), "lineCount", req.lineDecisions().size(), "overrides", overrides, "refusals", refusals));
        return new VerificationDtos.Result(h.id(), alerts, h.verifiedBy(), h.verifiedAt());
    }

    /** The prescriber's in-app list of refused lines (newest first). */
    @Transactional(readOnly = true)
    public List<VerificationDtos.Refusal> refusals(UUID doctorId) {
        return repo.refusalsFor(tenant.current(), doctorId, 50);
    }

    /** One dispensed line: the prescription item and the stocked item chosen for it. */
    record Dispensed(UUID prescriptionItemId, UUID itemId) {
    }

    /** The dispense's gate: the entry's latest open verification must cover every line being dispensed (never a refused one), and the alerts as of now must all be decided in it. */
    PharmacyVerificationRepository.Header requireVerified(PharmacyWorklistRepository.EntryRow entry, SignedRxLines.Signed signed, List<SignedRxLines.Line> rxLines, List<Dispensed> lines) {
        UUID t = tenant.current();
        UUID entryId = entry.id();
        PharmacyVerificationRepository.Header h = repo.latestOpen(t, entryId).orElseThrow(() -> verificationRequired(
                "A pharmacist must verify this prescription before it is dispensed."));
        List<PharmacyVerificationRepository.Decision> ds = repo.decisions(t, h.id());
        for (Dispensed l : lines) {
            if (ds.stream().anyMatch(d -> d.lineRef().equals(l.prescriptionItemId()) && "refuse".equals(d.decision()))) {
                throw new ApiException(HttpStatus.CONFLICT, "line-refused", "Line refused", "The pharmacist refused this line at verification; it cannot be dispensed.");
            }
            if (ds.stream().noneMatch(d -> d.lineRef().equals(l.prescriptionItemId()) && l.itemId().equals(d.itemId()))) {
                throw verificationRequired("This line and item were not verified; verify the prescription again.");
            }
        }
        Ctx c = new Ctx(entry, signed, rxLines);
        for (VerificationDtos.Alert a : alerts(c, lines.stream().map(l -> new Pair(l.prescriptionItemId(), l.itemId())).toList())) {
            if (a.requiresDecision() && ds.stream().noneMatch(d -> d.lineRef().equals(a.lineRef()) && a.code().equals(d.alertCode()) && "override".equals(d.decision()))) {
                throw new ApiException(HttpStatus.CONFLICT, "verification-stale", "Verify again",
                        "A safety alert has appeared since this prescription was verified; verify it again.");
            }
        }
        return h;
    }

    /** Uses the verification up for this dispense. Throws when another dispense got there first (the dispense then rolls back as a whole). */
    void consume(UUID verificationId, UUID dispenseId) {
        if (!repo.consume(tenant.current(), verificationId, dispenseId)) {
            throw verificationRequired("This verification was already used; verify the prescription again.");
        }
    }

    private record Pair(UUID lineRef, UUID itemId) {
    }

    private record Ctx(PharmacyWorklistRepository.EntryRow entry, SignedRxLines.Signed signed, List<SignedRxLines.Line> lines) {
    }

    private Ctx load(UUID entryId) {
        UUID t = tenant.current();
        PharmacyWorklistRepository.EntryRow e = entries.find(t, entryId).orElseThrow(() -> ApiException.notFound("The requested worklist entry was not found."));
        if ("expired".equals(e.status())) {
            throw PharmacyWorklistService.expired();
        }
        if ("dispensed".equals(e.status()) || "cancelled".equals(e.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-dispensable", "Cannot be dispensed", "This prescription is " + e.status() + ".");
        }
        SignedRxLines.Signed s = rx.signed(e.queueEntryId()).filter(x -> x.prescriptionId().equals(e.prescriptionId()))
                .orElseThrow(() -> ApiException.notFound("The prescription of this entry was not found."));
        return new Ctx(e, s, rx.forVisit(e.queueEntryId()));
    }

    private List<VerificationDtos.Alert> alerts(Ctx c, List<Pair> pairs) {
        Set<UUID> rxItems = new HashSet<>();
        c.lines.forEach(l -> rxItems.add(l.prescriptionItemId()));
        UUID t = tenant.current();
        List<DispenseSafety.Item> in = new ArrayList<>();
        for (Pair p : pairs) {
            if (!rxItems.contains(p.lineRef())) {
                throw invalid("Each line must be a line of this prescription.");
            }
            PharmacyModels.PharmacyItemRow item = items.findItem(t, p.itemId()).filter(PharmacyModels.PharmacyItemRow::active)
                    .orElseThrow(() -> invalid("The chosen item is not a stocked pharmacy item."));
            in.add(new DispenseSafety.Item(p.lineRef().toString(), item.name(), item.drugId()));
        }
        return safety.check(c.signed.patientId(), c.signed.prescriptionId(), in).stream()
                .map(a -> new VerificationDtos.Alert(UUID.fromString(a.ref()), a.code(), a.kind(), a.severity(), a.message(), a.requiresDecision())).toList();
    }

    private static ApiException verificationRequired(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "verification-required", "Pharmacist verification required", detail);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
