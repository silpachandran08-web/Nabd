package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.api.DispenseInvoicing;
import com.nabd.hms.pharmacy.dto.OfflineBillDtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-036: one offline bill in its own transaction. The receipt claim, the invoice (through billing's counter-sale path: Rx gate,
 * FEFO stock issue as immutable movement rows, tax, gapless number from the clinic series, payments) and the event commit together or
 * not at all, so a bill that cannot be billed leaves nothing behind and stays queued on the device.
 */
@Service
@Transactional
class OfflineBillWriter {

    private static final java.util.Set<String> OFFLINE_METHODS = java.util.Set.of("cash", "upi_unverified");
    /** the controlled-drug registers (not Schedule H1/X or the semi-controlled ones) */
    private static final java.util.Set<String> OFFLINE_BLOCKED_REGISTERS = java.util.Set.of("IN_NDPS", "SA_CONTROLLED", "AE_CD", "QA_CD");

    private final OfflineBillRepository repo;
    private final DispenseInvoicing invoicing;
    private final TenantContext tenant;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;
    private final SyncConflictService conflicts;
    private final ControlledRegisterRepository registers;

    OfflineBillWriter(OfflineBillRepository repo, DispenseInvoicing invoicing, TenantContext tenant, EventPublisher events, AuditService audit, ActorDirectory actors, ClinicClock clock,
                      SyncConflictService conflicts, ControlledRegisterRepository registers) {
        this.registers = registers;
        this.conflicts = conflicts;
        this.repo = repo;
        this.invoicing = invoicing;
        this.tenant = tenant;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
    }

    OfflineBillDtos.Result sync(UUID staffId, String ip, String deviceId, OfflineBillDtos.Bill bill) {
        UUID t = tenant.current();
        var seen = repo.find(t, bill.clientId());
        if (seen.isPresent()) {
            return new OfflineBillDtos.Result(bill.clientId(), "duplicate", seen.get().invoiceNumber(), seen.get().invoiceId(), null);
        }
        if (!bill.provisionalNo().startsWith("PH-OFF-" + deviceId + "-")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "provisional-no-invalid", "Provisional number invalid",
                    "The provisional number must be PH-OFF-<device>-<sequence> of the device that made the bill.");
        }
        if (repo.provisionalTaken(t, deviceId, bill.provisionalNo())) {
            throw new ApiException(HttpStatus.CONFLICT, "provisional-no-reused", "Provisional number reused", "Another bill of this device holds that number.");
        }
        // PHL-036/PHL-038: the device clock dates a GST invoice and the H1 register row, so refuse a clearly wrong one (future beyond 5 min of skew, or older than 90 days)
        Instant now = clock.now();
        if (bill.createdAt() != null && (bill.createdAt().isAfter(now.plus(java.time.Duration.ofMinutes(5)))
                || bill.createdAt().isBefore(now.minus(java.time.Duration.ofDays(90))))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "offline-bill-time", "Bill time implausible",
                    "The bill time is in the future or more than 90 days old; check the device clock.");
        }
        // PHL-038: money the device cannot confirm is never booked as collected, and a controlled drug is never sold on a queued bill
        for (OfflineBillDtos.Payment p : bill.payments() == null ? List.<OfflineBillDtos.Payment>of() : bill.payments()) {
            if (!OFFLINE_METHODS.contains(p.method())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "offline-payment-method", "Payment method not allowed offline",
                        "Offline bills take cash or 'UPI - verify later' only; card and confirmed UPI need the network.");
            }
            if ("upi_unverified".equals(p.method()) && (p.reference() == null || p.reference().isBlank())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "offline-upi-reference-required", "UPI reference required",
                        "A 'UPI - verify later' payment needs the customer's UPI reference.");
            }
        }
        for (OfflineBillDtos.Line l : bill.lines()) {
            if (registers.registerTypeOfCode(t, l.chargeCode()).filter(OFFLINE_BLOCKED_REGISTERS::contains).isPresent()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "offline-controlled-item", "Controlled item cannot be sold offline",
                        "A controlled drug cannot be sold on an offline bill; sell it with the network.");
            }
        }
        List<DispenseInvoicing.Line> lines = bill.lines().stream()
                .map(l -> new DispenseInvoicing.Line(l.chargeCode(), l.quantity(), l.prescriptionItemId(), l.scheduleAckReason())).toList();
        List<DispenseInvoicing.Payment> pay = bill.payments() == null ? List.of() : bill.payments().stream()
                .map(p -> new DispenseInvoicing.Payment(p.method(), p.amount(), p.reference())).toList();
        DispenseInvoicing.Issued issued;
        List<OfflineGateRelax.Finding> gate;
        OfflineGateRelax.begin(bill.createdAt()); // PHL-037: an Rx finding on a bill that already happened is recorded, not refused
        try {
            issued = invoicing.invoiceOffline(staffId, ip, lines, pay, deviceId, bill.provisionalNo(), bill.createdAt());
        } finally {
            gate = OfflineGateRelax.end();
        }
        repo.insert(t, bill.clientId(), deviceId, bill.provisionalNo(), issued.invoiceId(), bill.createdAt(), staffId);
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound("The seller was not found."));
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "pharmacy.offline_bill_synced", "invoice", issued.invoiceId(), null,
                Map.of("provisionalNo", bill.provisionalNo(), "deviceId", deviceId, "lineCount", lines.size()));
        events.publish(t, DomainEventType.PHARMACY_OFFLINE_BILL_SYNCED, issued.invoiceId(), Map.of("invoiceId", issued.invoiceId(),
                "provisionalNo", bill.provisionalNo(), "deviceId", deviceId));
        conflicts.detect(staffId, ip, issued.invoiceId(), bill, gate); // PHL-037: differences go to the review inbox, the bill stands
        return new OfflineBillDtos.Result(bill.clientId(), "created", issued.invoiceNumber(), issued.invoiceId(), null);
    }
}
