package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-001 (hazard H-04): the counter and the visit checkout may bill a prescription-only item (charge_catalogue.is_rx,
 * set by the clinic) only against a signed prescription line of the same tenant and patient with quantity left.
 * Which items are prescription-only is the clinic's data, not decided here. A refusal is 422 Problem+JSON with a
 * stable type (rx-required, rx-not-signed, rx-patient-mismatch, rx-quantity-exhausted, PHL-012 rx-expired, CLN-023 rx-revoked,
 * CLN-024 REFILLS_EXHAUSTED and rx-expired for a line past its own validity) plus an audit row and event
 * that survive the rolled-back checkout. PHL-020: a line may instead point at a recorded outside (paper/photo) prescription line
 * (paperRxLineId); PaperRxService checks those (rx-item-mismatch, rx-copy-required, document-not-clean, rx-expired, rx-quantity-exhausted).
 */
@Service
public class RxGate {

    /** One bill line as the gate sees it. */
    public record Line(String chargeCode, UUID catalogueId, boolean isRx, int quantity, UUID prescriptionItemId, UUID paperRxLineId) {
    }

    /** PHL-023: one counter-sale line with the seller's second confirmation (null when none was given). */
    public record CounterLine(String chargeCode, UUID catalogueId, String ackReason) {
    }

    /** refills: dispenses allowed after the first (CLN-024); lapsed: the line's own validity has passed. */
    record RxItemRow(UUID id, UUID patientId, String status, BigDecimal quantity, boolean revoked, int refills, boolean lapsed) {
    }

    public record RxLineResponse(UUID prescriptionItemId, UUID patientId, String patientName, String drugName, String dosage,
                                 BigDecimal quantity, BigDecimal remainingQty, Instant signedAt) {
    }

    private final RxGateRepository repo;
    private final RxGateBlockRecorder recorder;
    private final com.nabd.hms.common.TenantContext tenantContext;
    private final PharmacyWorklistRepository worklist;
    private final PaperRxService paper;
    private final ScheduleCounterService counter;
    private final com.nabd.hms.common.ClinicClock clock;
    private final com.nabd.hms.pharmacy.api.PharmacyTaxInputs inputs;

    RxGate(com.nabd.hms.pharmacy.api.PharmacyTaxInputs inputs, RxGateRepository repo, RxGateBlockRecorder recorder, com.nabd.hms.common.TenantContext tenantContext, PharmacyWorklistRepository worklist,
           PaperRxService paper, ScheduleCounterService counter, com.nabd.hms.common.ClinicClock clock) {
        this.clock = clock;
        this.inputs = inputs;
        this.counter = counter;
        this.paper = paper;
        this.worklist = worklist;
        this.repo = repo;
        this.recorder = recorder;
        this.tenantContext = tenantContext;
    }

    /**
     * Call inside the checkout transaction, before any line is written. Locks the linked prescription lines (FOR UPDATE,
     * id order) so two checkouts racing on one line run one after the other and the second sees the first's fill.
     *
     * @param patientId the visit's patient, or null for a counter sale (then every linked line must share one patient)
     * @return the patient the linked lines belong to (null when nothing is linked)
     */
    @Transactional
    public UUID check(UUID tenantId, UUID patientId, List<Line> lines, UUID staffId, String ip) {
        tenantContext.set(tenantId);
        for (Line l : lines) {
            if (l.prescriptionItemId() != null && l.paperRxLineId() != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                        "Link " + l.chargeCode() + " to a signed prescription line or to a paper prescription, not both.");
            }
            if (l.isRx() && l.prescriptionItemId() == null && l.paperRxLineId() == null) {
                block(tenantId, staffId, ip, l, "rx-required", "Prescription required",
                        l.chargeCode() + " is prescription-only. Link it to a signed prescription line before billing it.");
                continue; // PHL-037: only reached for an offline bill, where the finding is recorded and the bill stands
            }
        }
        paper.refusal(tenantId, lines).ifPresent(r -> block(tenantId, staffId, ip, r.line(), r.type(), r.title(), r.detail())); // PHL-020
        Map<UUID, Integer> requested = new LinkedHashMap<>();
        java.util.Set<UUID> noClaim = new java.util.HashSet<>(); // PHL-037: offline lines the gate let through with a finding: no claim is booked for them
        for (Line l : lines) {
            if (l.prescriptionItemId() != null) requested.merge(l.prescriptionItemId(), l.quantity(), Integer::sum);
        }
        if (requested.isEmpty()) return null;

        Map<UUID, RxItemRow> rows = repo.lockItems(tenantId, requested.keySet());
        Map<UUID, BigDecimal> dispensed = repo.dispensed(tenantId, requested.keySet()); // after the lock: sees committed fills
        Map<UUID, BigDecimal> elsewhere = repo.claimedElsewhere(requested.keySet());
        elsewhere.forEach((id, q) -> dispensed.merge(id, q, BigDecimal::add)); // PHL-034: another pharmacy's fill counts
        UUID owner = patientId;
        for (Line l : lines) {
            if (l.prescriptionItemId() == null) continue;
            RxItemRow row = rows.get(l.prescriptionItemId());
            if (row == null) { // unknown or another tenant's id: same answer, nothing leaked
                block(tenantId, staffId, ip, l, "rx-required", "Prescription required",
                        "The linked prescription line for " + l.chargeCode() + " was not found. Link a signed prescription line.");
                noClaim.add(l.prescriptionItemId());
                continue;
            }
            if (!"signed".equals(row.status())) {
                block(tenantId, staffId, ip, l, "rx-not-signed", "Prescription not signed",
                        "The linked prescription for " + l.chargeCode() + " is still a draft. The doctor must sign it first.");
            }
            if (row.revoked()) { // CLN-023: the prescriber revoked it after signing
                block(tenantId, staffId, ip, l, "rx-revoked", "Prescription revoked",
                        "The prescription for " + l.chargeCode() + " was revoked by the prescriber and can no longer be dispensed.");
            }
            if (owner == null) owner = row.patientId();
            else if (!owner.equals(row.patientId())) {
                block(tenantId, staffId, ip, l, "rx-patient-mismatch", "Prescription is for another patient",
                        "The linked prescription line for " + l.chargeCode() + " belongs to a different patient.");
            }
        }
        java.util.Set<UUID> lapsed = worklist.lapsedLines(tenantId, requested.keySet().toArray(UUID[]::new)); // PHL-012: In-house Rx validity
        for (Line l : lines) {
            if (l.prescriptionItemId() != null && !noClaim.contains(l.prescriptionItemId())
                    && (lapsed.contains(l.prescriptionItemId()) || rows.get(l.prescriptionItemId()).lapsed())) { // CLN-024: per-line validity
                block(tenantId, staffId, ip, l, "rx-expired", "Prescription expired",
                        "The prescription for " + l.chargeCode() + " has passed its validity date and can no longer be dispensed.");
            }
        }
        // PHL-015: a new fill (the earlier ones are complete) may not start before last fill + the refill interval
        Map<UUID, Instant> nextRefill = worklist.nextRefillAt(tenantId, requested.keySet().toArray(UUID[]::new));
        Instant now = clock.now();
        for (Line l : lines) {
            if (l.prescriptionItemId() == null || noClaim.contains(l.prescriptionItemId())) continue;
            RxItemRow row = rows.get(l.prescriptionItemId());
            BigDecimal done = dispensed.getOrDefault(row.id(), BigDecimal.ZERO);
            Instant next = nextRefill.get(row.id());
            // a request that goes past the end of the current fill (complete or not) starts a new fill
            boolean newFill = false;
            if (row.quantity() != null && row.quantity().signum() > 0 && done.signum() > 0) {
                BigDecimal fills = done.divideToIntegralValue(row.quantity());
                BigDecimal boundary = done.remainder(row.quantity()).signum() == 0 ? done : fills.add(BigDecimal.ONE).multiply(row.quantity());
                newFill = done.add(BigDecimal.valueOf(requested.get(row.id()))).compareTo(boundary) > 0;
            }
            if (next != null && newFill && now.isBefore(next)) {
                block(tenantId, staffId, ip, l, "refill-too-soon", "Refill too soon",
                        "The next fill of " + l.chargeCode() + " is allowed from " + next + ".");
            }
            BigDecimal after = done.add(BigDecimal.valueOf(requested.get(row.id())));
            BigDecimal allowed = allowance(row.quantity(), row.refills());
            // A line with no prescribed quantity has nothing to dispense against (fail safe).
            if (allowed == null || after.compareTo(allowed) > 0) {
                // CLN-024: the first fill is used up and every refill too: the pharmacist's answer is "no refills left"
                if (row.refills() > 0 && done.compareTo(allowed) >= 0) {
                    block(tenantId, staffId, ip, l, "REFILLS_EXHAUSTED", "No refills left",
                            "The prescription for " + l.chargeCode() + " has been dispensed with all " + row.refills() + " refills.");
                } else {
                    block(tenantId, staffId, ip, l, "rx-quantity-exhausted", "Prescription quantity used up",
                            "The linked prescription line for " + l.chargeCode() + " has "
                                    + remaining(allowed, dispensed.get(row.id())).toPlainString() + " left; this bill asks for "
                                    + requested.get(row.id()) + ".");
                }
                noClaim.add(row.id()); // PHL-037: reached only for an offline bill: the network claim is refused, the bill stands
            }
        }
        requested.forEach((id, q) -> { // PHL-034: the network sees this fill; rolls back with the bill
            if (noClaim.contains(id)) return;
            BigDecimal booked = repo.recordInHouse(id, BigDecimal.valueOf(q));
            // W14-CS-race backstop: booked short because another pharmacy claimed the units (a refill past the manifest legitimately books less)
            if (booked != null && booked.compareTo(BigDecimal.valueOf(q)) < 0 && elsewhere.getOrDefault(id, BigDecimal.ZERO).signum() > 0) {
                if (lines.stream().filter(x -> id.equals(x.prescriptionItemId())).findFirst().map(x -> OfflineGateRelax.collect("rx-claimed-elsewhere", x.chargeCode(), x.prescriptionItemId(), x.paperRxLineId())).orElse(false)) return; // PHL-037
                throw new ApiException(HttpStatus.CONFLICT, "rx-claimed-elsewhere", "Prescription claimed at another pharmacy",
                        "Another pharmacy filled part of this prescription line while this bill was being made.");
            }
        });
        return owner;
    }

    /**
     * PHL-001: a package bundles items sold without a prescription link, so a package that contains a prescription-only price-list
     * item (flag, schedule class or linked drug) is refused: 422 rx-required, audited. Bill that item on its own against a signed prescription.
     * Call in the sale's transaction with the tenant already set.
     */
    @Transactional
    public void refuseRxOnly(UUID tenantId, UUID staffId, String ip, Map<UUID, String> namesByCatalogueId) {
        java.util.Set<UUID> rx = inputs.rxOnly(namesByCatalogueId.keySet());
        for (Map.Entry<UUID, String> e : namesByCatalogueId.entrySet()) {
            if (!rx.contains(e.getKey())) continue;
            recorder.record(tenantId, staffId, ip, e.getValue(), e.getKey(), "rx-required");
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "rx-required", "Prescription required",
                    e.getValue() + " is prescription-only and cannot be sold inside a package. Bill it separately against a signed prescription.",
                    Map.of("chargeCode", e.getValue()));
        }
    }

    /**
     * PHL-023, counter sale only, inside its transaction and before anything is written: 422 schedule-ack-required for a line whose
     * schedule class needs the second confirmation and has no reason.
     *
     * @return call it with the invoice id once the invoice exists (same transaction): it audits the confirmations and, when no
     * registered pharmacist is on duty, that fact
     */
    public java.util.function.Consumer<UUID> checkCounterSale(UUID tenantId, List<CounterLine> lines, UUID staffId, String ip) {
        ScheduleCounterService.Checked checked = counter.check(tenantId, lines, staffId, ip);
        return invoiceId -> counter.record(tenantId, invoiceId, checked, staffId, ip);
    }

    /** OTC "Link prescription" picker: signed lines with quantity left for the patients on this phone number. */
    @Transactional
    public List<RxLineResponse> searchByPhone(UUID tenantId, String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() < 6) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Enter at least 6 digits of the phone number.");
        }
        tenantContext.set(tenantId);
        return repo.searchByPhone(tenantId, digits).stream()
                .filter(r -> r.remainingQty().signum() > 0).toList();
    }

    /** CLN-024: what a line may dispense in all: the prescribed quantity once plus once per refill; null without a quantity. */
    static BigDecimal allowance(BigDecimal quantity, int refills) {
        return quantity == null ? null : quantity.multiply(BigDecimal.valueOf(1L + refills));
    }

    static BigDecimal remaining(BigDecimal quantity, BigDecimal dispensed) {
        if (quantity == null) return BigDecimal.ZERO;
        return quantity.subtract(dispensed == null ? BigDecimal.ZERO : dispensed).max(BigDecimal.ZERO);
    }

    /** Records the refusal and throws 422, except for an offline bill's relaxed findings (PHL-037), which are noted and the caller goes on. */
    private void block(UUID tenantId, UUID staffId, String ip, Line l, String type, String title, String detail) {
        if (!counter.isControlled(tenantId, l.catalogueId()) && OfflineGateRelax.collect(type, l.chargeCode(), l.prescriptionItemId(), l.paperRxLineId())) return;
        recorder.record(tenantId, staffId, ip, l.chargeCode(), l.catalogueId(), type);
        throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, type, title, detail, Map.of("chargeCode", l.chargeCode()));
    }
}
