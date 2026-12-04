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

    PharmacyDispenseService(PharmacyWorklistRepository entries, PharmacyWorklistService worklist, PharmacyDispenseRepository repo, PharmacyRepository items,
                            RxGateRepository rxLines, SignedRxLines rx, StockCommands stock, DispenseInvoicing invoicing, TenantContext tenant,
                            EventPublisher events, AuditService audit, ActorDirectory actors, PractitionerRecords practitioners, DispenseHints hints, RefillService refills) {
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
        for (SignedRxLines.Line l : lines) {
            BigDecimal left = RxGate.remaining(RxGate.allowance(l.quantity(), l.refills()), done.get(l.prescriptionItemId())); // refills count, as in the gate
            Integer sig = RxQuantity.propose(l.dosage(), l.frequency(), l.duration(), l.sigPattern());
            Integer qty = left.signum() == 0 ? null : sig == null ? left.intValue() : Math.min(sig, left.intValue());
            PharmacyWorklistRepository.ItemRow hit = mapped.get(l.prescriptionItemId());
            out.add(proposalLine(t, l, left, qty, hit == null ? null : items.findItem(t, hit.id()).orElse(null)));
        }
        return new DispenseDtos.Proposal(entry.id(), entry.prescriptionId(), entry.patientName(), entry.status(), out);
    }

    private DispenseDtos.ProposalLine proposalLine(UUID t, SignedRxLines.Line l, BigDecimal left, Integer qty, PharmacyModels.PharmacyItemRow item) {
        String sig = String.join(" ", java.util.stream.Stream.of(l.dosage(), l.frequency(), l.duration()).filter(s -> s != null && !s.isBlank()).toList());
        if (item == null) {
            return new DispenseDtos.ProposalLine(l.prescriptionItemId(), l.drugName(), sig, null, null, null, l.quantity(), left, qty, null, null, null, false, List.of());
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
                item.packSize(), item.price(), item.taxRatePercent(), inStock, batches);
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
        SignedRxLines.Signed signed = rx.signed(entry.queueEntryId()).filter(s -> s.prescriptionId().equals(entry.prescriptionId()))
                .orElseThrow(() -> ApiException.notFound("The prescription of this entry was not found."));
        Set<UUID> rxItems = new HashSet<>();
        rx.forVisit(entry.queueEntryId()).forEach(l -> rxItems.add(l.prescriptionItemId()));
        List<DispenseInvoicing.Line> bill = new ArrayList<>();
        Set<UUID> seenItems = new HashSet<>(), seenLines = new HashSet<>();
        Map<UUID, String> durations = new HashMap<>();
        rx.forVisit(entry.queueEntryId()).forEach(l -> durations.put(l.prescriptionItemId(), l.duration()));
        Map<UUID, DispenseHints.Hint> hintMap = new HashMap<>();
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
            String code = items.findItem(t, l.itemId()).filter(PharmacyModels.PharmacyItemRow::active).map(PharmacyModels.PharmacyItemRow::code)
                    .orElseThrow(() -> invalid("The chosen item is not a stocked pharmacy item."));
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
        }
        if (bill.isEmpty()) {
            throw invalid("Nothing to dispense: every line is marked not dispensed.");
        }
        List<DispenseInvoicing.Payment> pay = req.payments() == null ? List.of() : req.payments().stream()
                .map(p -> new DispenseInvoicing.Payment(p.method(), p.amount(), p.reference())).toList();
        DispenseInvoicing.Issued issued;
        try {
            hints.set(hintMap);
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
        String entryStatus = entries.find(t, entry.id()).map(PharmacyWorklistRepository.EntryRow::status).orElse("partially_dispensed");
        String status = "dispensed".equals(entryStatus) ? "dispensed" : "partially_dispensed";
        String regNo = practitioners.find(List.of(signed.doctorId())).stream().findFirst().map(PractitionerRecords.Practitioner::registrationNo).orElse(null);
        repo.complete(t, id, entry.prescriptionId(), entry.id(), signed.patientId(), entry.doctorName(), regNo, repo.verifiedBy(t, entry.prescriptionId()), status);
        DispenseDtos.View view = repo.find(t, id).orElseThrow();
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.dispensed", "dispense", id, null,
                Map.of("invoiceId", issued.invoiceId(), "status", status, "lineCount", view.lines().size()));
        events.publish(t, DomainEventType.PHARMACY_DISPENSED, id, payload(t, view));
        refills.scheduleAfterDispense(t, id, signed.patientId(), rx.forVisit(entry.queueEntryId())); // PHL-031: when the supply runs out
        return new DispenseDtos.Created(id, issued.invoiceId(), issued.invoiceNumber(), status);
    }

    @Transactional(readOnly = true)
    public DispenseDtos.View get(UUID id) {
        return repo.find(tenant.current(), id).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public DispenseDtos.Page forPatient(UUID patientId, String cursor, int limit) {
        List<DispenseDtos.View> rows = repo.forPatient(tenant.current(), patientId, cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor), limit + 1);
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
