package com.nabd.hms.lab;

import com.nabd.hms.billing.api.DirectInvoicing;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabOrderRepository.ItemRow;
import com.nabd.hms.lab.LabOrderService.Expanded;
import com.nabd.hms.lab.LabWalkInDtos.PatientMatch;
import com.nabd.hms.lab.LabWalkInDtos.PatientMatches;
import com.nabd.hms.lab.LabWalkInDtos.ReferrerHit;
import com.nabd.hms.lab.LabWalkInDtos.ReferrerHits;
import com.nabd.hms.lab.LabWalkInDtos.WalkInPlaced;
import com.nabd.hms.lab.LabWalkInDtos.WalkInRequest;
import com.nabd.hms.lab.LabReferringDoctorRepository.Match;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.PatientSummaries;
import com.nabd.hms.patient.api.WalkInPatients;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PHL-057: the lab front desk's walk-in. One transaction composes the patient (returning, or new with name, phone, age and sex), the
 * referring doctor (picked, or typed and matched or created), the lab order (source walk_in) and its invoice with the payments, so a
 * failure anywhere leaves nothing behind. The order is not tied to a visit; the invoice is billing's, through billing.api.DirectInvoicing,
 * with tax from each test's price-list head (the tax engine decides what a diagnostic test is taxed at).
 */
@Service
public class LabWalkInService {

    private static final int SUGGESTIONS = 8;

    private final LabOrderService orderService;
    private final LabOrderRepository orders;
    private final LabReferringDoctorRepository referrers;
    private final WalkInPatients walkInPatients;
    private final PatientSummaries patients;
    private final PatientRefs patientRefs;
    private final DirectInvoicing invoicing;
    private final TenantContext tenantContext;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;

    LabWalkInService(LabOrderService orderService, LabOrderRepository orders, LabReferringDoctorRepository referrers, WalkInPatients walkInPatients,
                     PatientSummaries patients, PatientRefs patientRefs, DirectInvoicing invoicing, TenantContext tenantContext, ActorDirectory actors,
                     AuditService audit, EventPublisher events) {
        this.orderService = orderService;
        this.orders = orders;
        this.referrers = referrers;
        this.walkInPatients = walkInPatients;
        this.patients = patients;
        this.patientRefs = patientRefs;
        this.invoicing = invoicing;
        this.tenantContext = tenantContext;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
    }

    /** 409 duplicate-test-in-order, 409 possible-duplicate-patient, 422 test-inactive, 422 payment-mismatch, 404 patient or referrer unknown. */
    @Transactional
    public WalkInPlaced register(UUID staffId, String ip, WalkInRequest req) {
        UUID tenantId = tenantContext.current();
        if ((req.patientId() == null) == (req.newPatient() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Send a returning patient (patientId) or a new one (newPatient).");
        }
        Expanded ex = orderService.expand(tenantId, req.items(), true); // before anything is written: a repeat is refused before billing

        boolean patientCreated = req.newPatient() != null;
        UUID patientId = patientCreated
                ? walkInPatients.register(tenantId, staffId, req.newPatient().name(), req.newPatient().phone(), req.newPatient().ageYears(),
                        req.newPatient().gender(), Boolean.TRUE.equals(req.newPatient().confirmedNotDuplicate()))
                : patients.find(req.patientId()).orElseThrow(() -> ApiException.notFound("Patient not found.")).id();

        UUID referrerId = null;
        boolean referrerCreated = false;
        var ref = req.referrer();
        if (ref != null && ref.id() != null) {
            referrerId = referrers.find(tenantId, ref.id()).orElseThrow(() -> ApiException.notFound("Referring doctor not found.")).id();
        } else if (ref != null && ref.name() != null && !ref.name().isBlank()) {
            String key = LabReferringDoctorRepository.nameKey(ref.name());
            String reg = LabReferringDoctorRepository.regKey(ref.regNo());
            if (key.length() < 2 || ref.name().strip().length() > 120 || (reg != null && (reg.length() < 2 || reg.length() > 40))) { // the table CHECKs would be a 500
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                        "The referring doctor's name needs at least 2 characters and a registration number 2 to 40.");
            }
            Match m = referrers.matchOrCreate(tenantId, staffId, ref.name(), ref.regNo());
            referrerId = m.id();
            referrerCreated = m.created();
        }

        UUID orderId = orders.insertOrder(tenantId, patientId, null, null, null, "walk_in", "routine", "inhouse", null, null, referrerId);
        if (referrerId != null && Boolean.TRUE.equals(req.shareWithReferrer())) orders.setShareWithReferrer(tenantId, orderId, true);
        List<ItemRow> rows = orderService.itemRows(orderId, ex, Map.of());
        orders.insertItems(tenantId, orderId, rows);

        List<String> codes = ex.headIds().stream().map(h -> ex.heads().get(h).code()).toList();
        if (req.payments() != null && req.payments().size() > 1 && req.payments().stream().anyMatch(p -> p.amount() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Several payments each need an amount.");
        }
        List<DirectInvoicing.Payment> pay = req.payments() == null ? List.of()
                : req.payments().stream().map(p -> new DirectInvoicing.Payment(p.method(), p.amount(), p.reference())).toList();
        DirectInvoicing.Issued inv = invoicing.invoice(tenantId, staffId, ip, patientId, codes, pay);
        orders.setInvoice(tenantId, orderId, inv.invoiceId());

        events.publish(tenantId, DomainEventType.LAB_ORDER_PLACED, orderId, Map.of("orderId", orderId, "patientRef", patientRefs.refFor(patientId),
                "priority", "routine", "testCount", rows.size(), "source", "walk_in"));
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("source", "walk_in");
        after.put("tests", rows.size());
        after.put("invoiceId", inv.invoiceId());
        after.put("newPatient", patientCreated);
        after.put("referrer", referrerId != null);
        after.put("shareWithReferrer", referrerId != null && Boolean.TRUE.equals(req.shareWithReferrer()));
        after.put("paymentMethods", pay.stream().map(DirectInvoicing.Payment::method).distinct().toList());
        record(tenantId, staffId, ip, "lab.walk_in_registered", "lab_order", orderId, after);
        if (referrerCreated) record(tenantId, staffId, ip, "lab.referrer_created", "lab_referring_doctor", referrerId, Map.of("source", "walk_in"));

        int accessions = (int) ex.tests().values().stream().map(t -> t.container()).filter(c -> c != null && !c.isBlank()).collect(Collectors.toSet()).size();
        return new WalkInPlaced(orderId, LabOrderService.reference(orderId), inv.invoiceId(), inv.invoiceNumber(), inv.total(), inv.currency(), patientId,
                referrerId, accessions);
    }

    /** A returning patient by phone, as the desk types it. */
    @Transactional(readOnly = true)
    public PatientMatches patientsByPhone(String phone) {
        List<PatientMatch> out = walkInPatients.findByPhone(tenantContext.current(), phone).stream()
                .map(m -> new PatientMatch(m.id(), m.name(), m.mrn(), m.gender(), m.ageYears())).toList();
        return new PatientMatches(out);
    }

    @Transactional(readOnly = true)
    public ReferrerHits referrers(String q) {
        if (q == null || q.isBlank()) return new ReferrerHits(List.of());
        List<ReferrerHit> hits = referrers.search(tenantContext.current(), q, SUGGESTIONS);
        return new ReferrerHits(hits);
    }

    private void record(UUID tenantId, UUID actorId, String ip, String action, String entity, UUID entityId, Object after) {
        String[] a = actors.findActor(tenantId, actorId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", actorId, a[0], a[1], ip, action, entity, entityId, null, after);
    }
}
