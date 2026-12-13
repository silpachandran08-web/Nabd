package com.nabd.hms.pharmacy;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.Cursor;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.PractitionerRecords;
import com.nabd.hms.pharmacy.api.DispenseInvoicing;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.dto.DispenseDtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-014: one action turns a claimed e-Rx worklist entry into a bill. The invoice, its tax and payments (billing, through the
 * DispenseInvoicing port), the FEFO stock movements, the dispense and its batch rows, the worklist status, the audit row and the
 * pharmacy.dispensed.v1 event commit in this one transaction. The Rx gate (PHL-001) still refuses what the prescription does not allow.
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
@Service
@Transactional
public class PharmacyDispenseService {

    private static final String NOT_FOUND = "The requested dispense was not found.";

    private final PharmacyWorklistRepository entries;
    private final PharmacyWorklistService worklist;
    private final PharmacyDispenseRepository repo;
    private final PharmacyRepository items;
    private final RxGateRepository rxLines;
    private final SignedRxLines rx;
    private final StockCommands stock;
    private final DispenseInvoicing invoicing;
    private final TenantContext tenant;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final PractitionerRecords practitioners;
    private final DispenseHints hints;
    private final RefillService refills;
    private final PharmacyVerificationService verification;

    PharmacyDispenseService(PharmacyWorklistRepository entries, PharmacyWorklistService worklist, PharmacyDispenseRepository repo, PharmacyRepository items,
                            RxGateRepository rxLines, SignedRxLines rx, StockCommands stock, DispenseInvoicing invoicing, TenantContext tenant,
                            EventPublisher events, AuditService audit, ActorDirectory actors, PractitionerRecords practitioners, DispenseHints hints, RefillService refills,
                            PharmacyVerificationService verification) {
        this.entries = entries;
        this.worklist = worklist;
        this.repo = repo;
        this.items = items;
        this.rxLines = rxLines;
        this.rx = rx;
        this.stock = stock;
        this.invoicing = invoicing;
        this.tenant = tenant;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.practitioners = practitioners;
        this.hints = hints;
        this.refills = refills;
        this.verification = verification;
    }

    /** The pre-filled bill: every signed line of the prescription with its mapped item (null = "choose item"), the quantity to dispense and the FEFO batches. */
    // not readOnly: findItem row-locks the item (FOR UPDATE), which Postgres refuses in a read-only transaction
    public DispenseDtos.Proposal proposal(UUID worklistEntryId, UUID prescriptionId) {
        UUID t = tenant.current();
        PharmacyWorklistRepository.EntryRow entry = entry(t, worklistEntryId, prescriptionId);
        List<SignedRxLines.Line> lines = rx.forVisit(entry.queueEntryId());
        Map<UUID, PharmacyWorklistRepository.ItemRow> mapped = worklist.match(t, lines);
        Map<UUID, BigDecimal> done = rxLines.dispensed(t, lines.stream().map(SignedRxLines.Line::prescriptionItemId).toList());
        List<DispenseDtos.ProposalLine> out = new ArrayList<>();
        Set<UUID> forbidden = repo.noSubstitution(t, lines.stream().map(SignedRxLines.Line::prescriptionItemId).toArray(UUID[]::new));
        String market = items.tenantMarket(t);
        for (SignedRxLines.Line l : lines) {
            BigDecimal left = RxGate.remaining(RxGate.allowance(l.quantity(), l.refills()), done.get(l.prescriptionItemId())); // refills count, as in the gate
            Integer sig = RxQuantity.propose(l.dosage(), l.frequency(), l.duration(), l.sigPattern());
            Integer qty = left.signum() == 0 ? null : sig == null ? left.intValue() : Math.min(sig, left.intValue());
            PharmacyWorklistRepository.ItemRow hit = mapped.get(l.prescriptionItemId());
            out.add(proposalLine(t, market, l, left, qty, hit == null ? null : items.findItem(t, hit.id()).orElse(null), forbidden.contains(l.prescriptionItemId())));
        }
        return new DispenseDtos.Proposal(entry.id(), entry.prescriptionId(), entry.patientName(), entry.status(), out);
    }

    private DispenseDtos.ProposalLine proposalLine(UUID t, String market, SignedRxLines.Line l, BigDecimal left, Integer qty, PharmacyModels.PharmacyItemRow item,
                                                   boolean noSubstitution) {
        String sig = String.join(" ", java.util.stream.Stream.of(l.dosage(), l.frequency(), l.duration()).filter(s -> s != null && !s.isBlank()).toList());
        if (item == null) {
            return new DispenseDtos.ProposalLine(l.prescriptionItemId(), l.drugName(), sig, null, null, null, l.quantity(), left, qty, null, null, null, false, List.of(),
                    noSubstitution, substitutes(t, market, l, left, noSubstitution, null));
        }
        List<DispenseDtos.Batch> batches = List.of();
        boolean inStock = false;
        if (qty != null) {
            try {
                List<StockCommands.Pick> picks = stock.pick(item.id(), qty, RxQuantity.days(l.duration()));
                Map<UUID, String> nos = repo.batchNos(t, picks.stream().map(StockCommands.Pick::batchId).toArray(UUID[]::new));
                batches = picks.stream().map(p -> new DispenseDtos.Batch(p.batchId(), nos.get(p.batchId()), p.expiryDate(), p.qty(), p.warning())).toList();
                inStock = true;
            } catch (ApiException e) { // too little usable stock, or only expired stock: the line shows "out of stock", the pharmacist decides
                inStock = false;
            }
        }
        return new DispenseDtos.ProposalLine(l.prescriptionItemId(), l.drugName(), sig, item.id(), item.name(), item.code(), l.quantity(), left, qty,
                item.packSize(), item.price(), item.taxRatePercent(), inStock, batches, noSubstitution,
                inStock ? List.of() : substitutes(t, market, l, left, noSubstitution, item.id()));
    }

    /** PHL-016: offered only for a coded line that is short (no stocked item, or none usable), still has something left to dispense, and that the prescriber allowed. */
    private List<DispenseDtos.Equivalent> substitutes(UUID t, String market, SignedRxLines.Line l, BigDecimal left, boolean noSubstitution, UUID exceptItemId) {
        return noSubstitution || l.drugId() == null || left.signum() == 0 ? List.of() : repo.equivalents(t, market, l.drugId(), exceptItemId);
    }

    /** PHL-016: GET /v1/pharmacy/items/{id}/equivalents. The product is drugMasterId, else the item's own drug master link; an unlinked item has none. */
    @Transactional(readOnly = true)
    public List<DispenseDtos.Equivalent> equivalents(UUID itemId, String drugMasterId) {
        UUID t = tenant.current();
        PharmacyModels.PharmacyItemRow item = items.findItem(t, itemId).orElseThrow(() -> ApiException.notFound("The requested item was not found."));
        String drug = drugMasterId != null && !drugMasterId.isBlank() ? drugMasterId : item.drugId();
        return drug == null ? List.of() : repo.equivalents(t, items.tenantMarket(t), drug, itemId);
    }

    public DispenseDtos.Created dispense(UUID staffId, String ip, DispenseDtos.Request req) {
        UUID t = tenant.current();
        PharmacyWorklistRepository.EntryRow entry = entry(t, req.worklistEntryId(), req.prescriptionId());
        if ("expired".equals(entry.status())) {
            throw PharmacyWorklistService.expired();
        }
        if ("dispensed".equals(entry.status()) || "cancelled".equals(entry.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-dispensable", "Cannot be dispensed", "This prescription is " + entry.status() + ".");
        }
        if (!staffId.equals(entry.claimedBy())) {
            throw new ApiException(HttpStatus.CONFLICT, "entry-not-claimed", "Not claimed by you",
                    entry.claimedBy() == null ? "Start this prescription (claim it) before dispensing." : "Taken by " + entry.claimedByName() + ".");
        }
        if (!worklist.counselled(entry.id())) { // CLN-025 AC5: the pharmacist's counselling sign-off comes first
            throw new ApiException(HttpStatus.CONFLICT, "counselling-required", "Counselling sign-off needed",
                    "Record the counselling sign-off before dispensing this prescription.");
        }
        SignedRxLines.Signed signed = rx.signed(entry.queueEntryId()).filter(s -> s.prescriptionId().equals(entry.prescriptionId()))
                .orElseThrow(() -> ApiException.notFound("The prescription of this entry was not found."));
        List<SignedRxLines.Line> rxLinesOfVisit = rx.forVisit(entry.queueEntryId());
        Map<UUID, SignedRxLines.Line> rxById = new HashMap<>();
        rxLinesOfVisit.forEach(l -> rxById.put(l.prescriptionItemId(), l));
        Set<UUID> rxItems = rxById.keySet();
        Map<UUID, PharmacyWorklistRepository.ItemRow> prescribed = worklist.match(t, rxLinesOfVisit);
        Set<UUID> forbidden = repo.noSubstitution(t, rxItems.toArray(UUID[]::new));
        String market = items.tenantMarket(t);
        List<Substituted> substituted = new ArrayList<>();
        List<DispenseInvoicing.Line> bill = new ArrayList<>();
        Set<UUID> seenItems = new HashSet<>(), seenLines = new HashSet<>();
        Map<UUID, String> durations = new HashMap<>();
        rx.forVisit(entry.queueEntryId()).forEach(l -> durations.put(l.prescriptionItemId(), l.duration()));
        Map<UUID, DispenseHints.Hint> hintMap = new HashMap<>();
        List<PharmacyVerificationService.Dispensed> dispensing = new ArrayList<>();
        for (DispenseDtos.LineRequest l : req.lines()) {
            if (!rxItems.contains(l.prescriptionItemId()) || !seenLines.add(l.prescriptionItemId())) {
                throw invalid("Each line must be a different line of this prescription.");
            }
            if (l.notDispensedReason() != null && !l.notDispensedReason().isBlank()) {
                continue; // marked not dispensed: stays open on the prescription, billed nowhere
            }
            if (l.itemId() == null || l.qty() == null) {
                throw invalid("Choose an item and a quantity, or mark the line not dispensed with a reason.");
            }
            if (!seenItems.add(l.itemId())) {
                throw invalid("An item can be on one line only; combine the quantities.");
            }
            PharmacyModels.PharmacyItemRow chosen = items.findItem(t, l.itemId()).filter(PharmacyModels.PharmacyItemRow::active)
                    .orElseThrow(() -> invalid("The chosen item is not a stocked pharmacy item."));
            String code = chosen.code();
            SignedRxLines.Line rl = rxById.get(l.prescriptionItemId());
            PharmacyWorklistRepository.ItemRow mappedItem = prescribed.get(l.prescriptionItemId());
            // a coded line filled with something other than its matched item or its own product is a substitution (PHL-016)
            boolean isSubstitution = rl.drugId() != null && (mappedItem == null || !mappedItem.id().equals(l.itemId())) && !rl.drugId().equals(chosen.drugId());
            // a free-text line has no drug identity to match, so a no-substitution flag means only its own matched item may be filled (PHL-016)
            if (rl.drugId() == null && forbidden.contains(l.prescriptionItemId()) && (mappedItem == null || !mappedItem.id().equals(l.itemId()))) {
                throw new ApiException(HttpStatus.CONFLICT, "substitution-not-allowed", "Substitution not allowed", "The prescriber marked this line no substitution.");
            }
            if (isSubstitution || l.substitution() != null) {
                substituted.add(checkSubstitution(t, market, l, rl, isSubstitution, forbidden.contains(l.prescriptionItemId()), mappedItem == null ? null : mappedItem.id()));
            }
            List<DispenseHints.Pick> picks = null;
            if (l.batchPicks() != null && !l.batchPicks().isEmpty()) {
                if (l.fefoOverrideReason() == null || l.fefoOverrideReason().isBlank()) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "override-reason-required", "Reason required",
                            "Choosing a batch other than the first-expiry one needs a reason.");
                }
                if (l.batchPicks().stream().mapToInt(DispenseDtos.BatchPickRequest::qty).sum() != l.qty()
                        || l.batchPicks().stream().map(DispenseDtos.BatchPickRequest::batchId).distinct().count() != l.batchPicks().size()) {
                    throw invalid("The chosen batches must be different and add up to the quantity of the line.");
                }
                picks = l.batchPicks().stream().map(b -> new DispenseHints.Pick(b.batchId(), b.qty())).toList();
            }
            hintMap.put(l.itemId(), new DispenseHints.Hint(RxQuantity.days(durations.get(l.prescriptionItemId())), picks,
                    picks == null ? null : l.fefoOverrideReason().trim(), staffId));
            bill.add(new DispenseInvoicing.Line(code, l.qty(), l.prescriptionItemId(), l.scheduleAckReason()));
            dispensing.add(new PharmacyVerificationService.Dispensed(l.prescriptionItemId(), l.itemId()));
        }
        if (bill.isEmpty()) {
            throw invalid("Nothing to dispense: every line is marked not dispensed.");
        }
        // PHL-017: the hard gate. No verification of exactly these lines and items, no dispense; nothing below this runs without it.
        PharmacyVerificationRepository.Header verified = verification.requireVerified(entry, signed, rxLinesOfVisit, dispensing);
        List<DispenseInvoicing.Payment> pay = req.payments() == null ? List.of() : req.payments().stream()
                .map(p -> new DispenseInvoicing.Payment(p.method(), p.amount(), p.reference())).toList();
        DispenseInvoicing.Issued issued;
        try {
            hints.set(hintMap);
            hints.setWitness(req.witnessStaffId() == null ? null : new DispenseHints.Witness(req.witnessStaffId(), req.witnessPin()));
            issued = invoicing.invoice(staffId, ip, bill, pay);
        } catch (ApiException e) {
            if ("insufficient-stock".equals(e.typeSlug())) { // the spec's code for "not enough on the shelf" is 409
                throw new ApiException(HttpStatus.CONFLICT, e.typeSlug(), e.title(), e.getMessage());
            }
            throw e;
        } finally {
            hints.clear();
        }
        UUID id = repo.idByInvoice(t, issued.invoiceId()).orElseThrow(() -> new IllegalStateException("dispense row missing for invoice " + issued.invoiceId()));
        repo.insertLines(t, id, issued.invoiceId());
        substituted.forEach(s -> repo.markSubstitution(t, id, s.prescriptionItemId(), s.itemId(), s.fromItemId(), s.reason()));
        String entryStatus = entries.find(t, entry.id()).map(PharmacyWorklistRepository.EntryRow::status).orElse("partially_dispensed");
        String status = "dispensed".equals(entryStatus) ? "dispensed" : "partially_dispensed";
        String regNo = practitioners.find(List.of(signed.doctorId())).stream().findFirst().map(PractitionerRecords.Practitioner::registrationNo).orElse(null);
        repo.complete(t, id, entry.prescriptionId(), entry.id(), signed.patientId(), entry.doctorName(), regNo, verified.verifiedBy(), verified.verifiedAt(), status);
        verification.consume(verified.id(), id);
        DispenseDtos.View view = repo.find(t, id).orElseThrow();
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.dispensed", "dispense", id, null,
                substituted.isEmpty() ? Map.of("invoiceId", issued.invoiceId(), "status", status, "lineCount", view.lines().size())
                        : Map.of("invoiceId", issued.invoiceId(), "status", status, "lineCount", view.lines().size(),
                                "substitutions", substituted.stream().map(s -> Map.of("prescriptionItemId", s.prescriptionItemId(), "itemId", s.itemId(),
                                        "fromItemId", String.valueOf(s.fromItemId()))).toList()));
        events.publish(t, DomainEventType.PHARMACY_DISPENSED, id, payload(t, view));
        refills.scheduleAfterDispense(t, id, signed.patientId(), rx.forVisit(entry.queueEntryId())); // PHL-031: when the supply runs out
        return new DispenseDtos.Created(id, issued.invoiceId(), issued.invoiceNumber(), status);
    }

    /**
     * PHL-014 one click: bills every line the proposal can fill as prescribed (exact quantity, the matched item, FEFO batches, catalogue price); a line with no item,
     * no usable (unexpired) stock or nothing left stays open for the pharmacist. No substitution, no round-up to packs (DECISIONS_PENDING). It goes through
     * dispense(), so the claim, counselling, verification, Rx quantity gate and controlled-drug witness/ack gates all still apply. A repeat click replays the first result.
     */
    public DispenseDtos.FromRxResult fromRx(UUID staffId, String ip, DispenseDtos.FromRxRequest req) {
        UUID t = tenant.current();
        PharmacyWorklistRepository.EntryRow entry = entry(t, req.worklistEntryId(), req.prescriptionId());
        if ("expired".equals(entry.status())) { // status gates first: never a 400 or a replay for an expired or cancelled entry
            throw PharmacyWorklistService.expired();
        }
        if ("cancelled".equals(entry.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-dispensable", "Cannot be dispensed", "This prescription is cancelled.");
        }
        Optional<DispenseDtos.Created> prior = repo.latestForEntry(t, entry.id());
        if ("dispensed".equals(entry.status()) && prior.isPresent()) {
            return replay(prior.get(), true);
        }
        Map<String, PharmacyModels.RuleRow> rules = items.rulesForMarket(items.tenantMarket(t)).stream()
                .collect(java.util.stream.Collectors.toMap(PharmacyModels.RuleRow::code, java.util.function.Function.identity()));
        int scheduledFillable = 0;
        List<DispenseDtos.LineRequest> lines = new ArrayList<>();
        List<UUID> skipped = new ArrayList<>();
        for (DispenseDtos.ProposalLine p : proposal(entry.id(), null).lines()) {
            // one click bills at most the prescribed quantity of one fill: an unreadable sig (qty = whole refill allowance) or a sig above one fill is the pharmacist's choice
            boolean fillable = p.itemId() != null && p.inStock() && p.proposedQty() != null && p.proposedQty() <= p.prescribedQty().intValue();
            if (fillable) {
                PharmacyModels.RuleRow rule = rules.get(items.scheduleClassOf(t, p.itemId()).orElse("OTC"));
                if (rule != null && (rule.requiresRx() || rule.dispenseAckRequired() || rule.register() != null)) {
                    scheduledFillable++;
                }
            } else {
                skipped.add(p.prescriptionItemId());
            }
            lines.add(new DispenseDtos.LineRequest(p.prescriptionItemId(), fillable ? p.itemId() : null, fillable ? p.proposedQty() : null,
                    fillable ? null : "Needs pharmacist choice", fillable ? req.scheduleAckReason() : null, null, null, null));
        }
        if (scheduledFillable > 1) { // RC7-D2: never share one scheduleAckReason across multiple scheduled lines
            throw new ApiException(HttpStatus.CONFLICT, "multiple-scheduled-lines", "Dispense line by line",
                    "One-click billing handles at most one scheduled medicine at a time; dispense each scheduled line individually.");
        }
        if (skipped.size() == lines.size()) {
            if (prior.isPresent()) return replay(prior.get(), true); // a partial entry whose remaining lines still cannot be filled: the earlier bill stands
            throw invalid("Nothing can be billed in one action: choose items or stock for the lines.");
        }
        DispenseDtos.Created c = dispense(staffId, ip, new DispenseDtos.Request(entry.id(), null, lines, null, req.witnessStaffId(), req.witnessPin()));
        return new DispenseDtos.FromRxResult(c.dispenseId(), c.invoiceId(), c.invoiceNumber(), c.status(), false, skipped);
    }

    private static DispenseDtos.FromRxResult replay(DispenseDtos.Created c, boolean replayed) {
        return new DispenseDtos.FromRxResult(c.dispenseId(), c.invoiceId(), c.invoiceNumber(), c.status(), replayed, List.of());
    }

    private record Substituted(UUID prescriptionItemId, UUID itemId, UUID fromItemId, String reason) {
    }

    /** PHL-016: consent and a reason are mandatory, the prescriber must not have forbidden it, and the item must be a stocked equivalent (never a controlled class). */
    private Substituted checkSubstitution(UUID t, String market, DispenseDtos.LineRequest l, SignedRxLines.Line rl, boolean isSubstitution, boolean forbidden, UUID fromItemId) {
        if (!isSubstitution) {
            throw invalid("Substitution consent was given for a line that is not substituted.");
        }
        if (forbidden) {
            throw new ApiException(HttpStatus.CONFLICT, "substitution-not-allowed", "Substitution not allowed", "The prescriber marked this line no substitution.");
        }
        if (l.substitution() == null || !Boolean.TRUE.equals(l.substitution().consent())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "substitution-consent-required", "Consent required",
                    "Substituting needs the patient's consent and a reason.");
        }
        if (repo.equivalents(t, market, rl.drugId(), null).stream().noneMatch(e -> e.itemId().equals(l.itemId()))) {
            throw new ApiException(HttpStatus.CONFLICT, "not-equivalent", "Not an equivalent",
                    "The chosen item is not a stocked equivalent (same ingredients, strength and form) of the prescribed medicine.");
        }
        return new Substituted(l.prescriptionItemId(), l.itemId(), fromItemId, l.substitution().reason().trim());
    }

    @Transactional(readOnly = true)
    public DispenseDtos.View get(UUID id) {
        return repo.find(tenant.current(), id).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public DispenseDtos.Page forPatient(UUID patientId, String cursor, int limit) {
        UUID t = tenant.current();
        if (!repo.patientExists(t, patientId)) {
            throw ApiException.notFound("Patient not found.");
        }
        List<DispenseDtos.View> rows = repo.forPatient(t, patientId, cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor), limit + 1);
        String next = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            DispenseDtos.View last = rows.get(limit - 1);
            next = new Cursor(last.dispensedAt(), last.id()).encode();
        }
        return new DispenseDtos.Page(rows, next);
    }

    private PharmacyWorklistRepository.EntryRow entry(UUID t, UUID entryId, UUID prescriptionId) {
        if ((entryId == null) == (prescriptionId == null)) {
            throw invalid("Give the worklist entry or the prescription, one of them.");
        }
        return (entryId != null ? entries.find(t, entryId) : entries.findByPrescription(t, prescriptionId))
                .orElseThrow(() -> ApiException.notFound("The requested worklist entry was not found."));
    }

    /** Ids and quantities only (no patient name or free text); scheduleClass is the statutory class snapshotted on the line. */
    private Map<String, Object> payload(UUID t, DispenseDtos.View v) {
        Map<UUID, Map<String, Object>> byItem = new LinkedHashMap<>();
        for (DispenseDtos.ViewLine l : v.lines()) {
            byItem.merge(l.itemId(), new LinkedHashMap<>(Map.of("itemId", l.itemId(), "qty", l.qty(), "scheduleClass", String.valueOf(l.scheduleClass()))),
                    (a, b) -> {
                        a.put("qty", (int) a.get("qty") + (int) b.get("qty"));
                        return a;
                    });
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenantId", t);
        p.put("dispenseId", v.id());
        p.put("prescriptionId", v.prescriptionId());
        p.put("lines", List.copyOf(byItem.values()));
        p.put("partial", !"dispensed".equals(v.status()));
        return p;
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
