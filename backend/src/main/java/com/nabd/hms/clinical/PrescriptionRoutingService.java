package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxRoutingDtos;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.exchange.api.RxNetwork;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.api.RxRouting;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-025: where a signed prescription is filled. At sign each line gets dispense_here (in-house: all; hybrid: the lines whose drug is
 * linked to an active stocked item; external: left unset, the Rx is never routed). The prescriber or pharmacist then records the patient's
 * choice: clinic_pharmacy (the split stands) or patient_choice (everything is bought outside and the Rx leaves the dispensing queue).
 * PHL-034: the same sign publishes the Rx to the network so another clinic's pharmacy can verify and dispense it.
 */
@Service
@Transactional
public class PrescriptionRoutingService {

    static final String CLINIC = "clinic_pharmacy";
    static final String PATIENT = "patient_choice";

    private final PrescriptionRoutingRepository repo;
    private final PrescriptionRepository prescriptions;
    private final PrescriptionPrintRepository print;
    private final RxRouting pharmacy;
    private final RxNetwork network;
    private final TenantContext tenant;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;

    PrescriptionRoutingService(PrescriptionRoutingRepository repo, PrescriptionRepository prescriptions, PrescriptionPrintRepository print,
                               RxRouting pharmacy, RxNetwork network, TenantContext tenant, AuditService audit, ActorDirectory actors, EventPublisher events) {
        this.repo = repo;
        this.prescriptions = prescriptions;
        this.print = print;
        this.pharmacy = pharmacy;
        this.network = network;
        this.tenant = tenant;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
    }

    /** At sign, while the prescription is still a draft. External mode leaves every line unset. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void stampDispenseHere(UUID tenantId, UUID prescriptionId) {
        String mode = pharmacy.mode();
        if ("external".equals(mode)) {
            return;
        }
        List<PrescriptionRoutingRepository.Line> lines = repo.lines(tenantId, prescriptionId);
        Set<String> stocked = "in_house".equals(mode) ? null
                : pharmacy.stockedKeys(lines.stream().map(PrescriptionRoutingRepository.Line::drugId).toList(),
                        lines.stream().map(PrescriptionRoutingRepository.Line::drugName).toList());
        for (PrescriptionRoutingRepository.Line l : lines) {
            repo.setDispenseHere(tenantId, l.id(), stocked == null || (l.drugId() != null && stocked.contains(l.drugId()))
                    || (l.drugName() != null && stocked.contains(l.drugName().strip().toLowerCase())));
        }
    }

    /** PHL-034: right after the QR token is issued. Lines without a prescribed quantity cannot be claimed against, so they stay off the network. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void publishToNetwork(UUID tenantId, PrescriptionPrintRepository.Header h, java.time.Instant validUntil) {
        List<RxNetwork.Line> lines = new ArrayList<>();
        for (PrescriptionModels.PrescriptionItemRow i : prescriptions.findItems(tenantId, h.prescriptionId())) {
            if (i.quantity() == null || i.quantity().signum() <= 0) {
                continue;
            }
            BigDecimal allowance = i.quantity().multiply(BigDecimal.valueOf(1L + i.refillsAllowed()));
            lines.add(new RxNetwork.Line(i.id().toString(), i.drugName(), RxPdf.join(" ", i.dosage(), i.frequency(), i.duration()), allowance));
        }
        if (lines.isEmpty()) {
            return;
        }
        PrescriptionPrintRepository.Person who = h.signerId() == null ? null : print.findPerson(tenantId, h.signerId()).orElse(null);
        network.publish(h.prescriptionId(), who == null ? null : who.name(), h.signerRegistrationNo(), h.signedAt(), validUntil, lines);
    }

    public void withdrawFromNetwork(UUID prescriptionId) {
        network.revoke(prescriptionId);
    }

    /** 409 MODE_EXTERNAL for an external-mode clinic; 409 NOT_SIGNED for a draft; repeating the recorded choice changes and audits nothing. */
    public RxRoutingDtos.Response route(UUID staffId, String ip, UUID queueEntryId, String choice, String reason) {
        if (!CLINIC.equals(choice) && !PATIENT.equals(choice)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid choice", "choice must be clinic_pharmacy or patient_choice.");
        }
        UUID t = tenant.current();
        if ("external".equals(pharmacy.mode())) {
            throw new ApiException(HttpStatus.CONFLICT, "MODE_EXTERNAL", "No clinic pharmacy",
                    "This clinic has no pharmacy, so a prescription is not routed; the patient chooses where to buy.");
        }
        PrescriptionRoutingRepository.Rx rx = repo.lockByQueueEntry(t, queueEntryId).orElseThrow(ApiException::notFound);
        if (!"signed".equals(rx.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_SIGNED", "Prescription not signed", "Only a signed prescription can be routed.");
        }
        if (choice.equals(rx.choice())) {
            return view(t, rx, choice);
        }
        if (PATIENT.equals(rx.choice())) {
            throw new ApiException(HttpStatus.CONFLICT, "ROUTING_FINAL", "Routing already decided",
                    "The patient chose to buy elsewhere and the prescription left the dispensing queue.");
        }
        repo.saveChoice(t, rx.id(), choice, staffId);
        if (PATIENT.equals(choice)) {
            pharmacy.withdrawFromQueue(rx.id());
        }
        RxRoutingDtos.Response out = view(t, rx, choice);
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        // the free-text reason stays in the audit row only; the event carries ids and counts
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, "prescription.routed", "prescription", rx.id(), null,
                Map.of("choice", choice, "reason", reason == null ? "" : reason.strip(), "hereCount", out.sections().here().size(),
                        "outsideCount", out.sections().outside().size(), "queueEntryId", queueEntryId.toString()));
        events.publish(t, DomainEventType.PRESCRIPTION_ROUTED, rx.id(), Map.of("tenantId", t, "prescriptionId", rx.id(), "choice", choice,
                "hereCount", out.sections().here().size(), "outsideCount", out.sections().outside().size()));
        return out;
    }

    @Transactional(readOnly = true)
    public RxRoutingDtos.Response get(UUID queueEntryId) {
        UUID t = tenant.current();
        PrescriptionRoutingRepository.Rx rx = repo.findByQueueEntry(t, queueEntryId).orElseThrow(ApiException::notFound);
        return view(t, rx, rx.choice());
    }

    private RxRoutingDtos.Response view(UUID t, PrescriptionRoutingRepository.Rx rx, String choice) {
        List<UUID> here = new ArrayList<>();
        List<UUID> outside = new ArrayList<>();
        for (PrescriptionRoutingRepository.Line l : repo.lines(t, rx.id())) {
            (PATIENT.equals(choice) || Boolean.FALSE.equals(l.dispenseHere()) ? outside : here).add(l.id());
        }
        List<RxRoutingDtos.NetworkDispense> net = network.claimsFor(rx.id()).stream().map(c -> new RxRoutingDtos.NetworkDispense(c.claimantDisplayName(), c.claimedAt())).toList();
        return new RxRoutingDtos.Response(choice, new RxRoutingDtos.Sections(here, outside), net);
    }
}
