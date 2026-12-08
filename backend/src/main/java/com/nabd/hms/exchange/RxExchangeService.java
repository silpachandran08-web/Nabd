package com.nabd.hms.exchange;

import com.nabd.hms.clinical.api.SignedConsults;
import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.clinical.api.SignedRxPdf;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.exchange.RxExchangeRepository.Submission;
import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ConsultFhir;
import com.nabd.hms.exchange.api.RxRecordExchange;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.exchange.internal.hie.HieTransport.Ack;
import com.nabd.hms.exchange.internal.hie.HieTransport.Message;
import com.nabd.hms.iam.api.PractitionerRecords;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.patient.api.ConsentRegistry;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.queue.api.VisitEncounters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-028: a signed prescription of an ABHA-linked patient reaches the patient's ABHA locker as an ABDM PrescriptionRecord. Same order as PHL-051's lab
 * exchange: {@link #onSigned} queues a row inside the signing event's tenant transaction; the job then calls {@link #runTenant}: claim (short transaction),
 * prepare (short transaction: re-check every gate, build and check the bundle), send the care-context link (NO transaction), record (short transaction).
 *
 * <p>Fail closed: nothing is queued or sent unless the prescription is signed and not revoked, carries no sensitivity label, the clinic has ABDM on with a verified
 * HFR id, the patient has an ABHA, granted data-processing consent and no exchange opt-out; every gate is checked again at send time, so an opt-out or a revocation
 * after signing stops it. A bundle that fails {@link FhirMapper#checkPrescriptionRecord} is never sent. The link announces the care context and the bundle hash;
 * the bundle is pulled later through the consent-scoped adapter. Never logs a bundle, a name or an identifier.
 */
@Service
class RxExchangeService implements RxRecordExchange {

    static final int MAX_ATTEMPTS = 6;
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final Duration BACKOFF = Duration.ofMinutes(1);
    private static final Duration BACKOFF_CAP = Duration.ofHours(1);
    private static final int BATCH = 50;
    private static final String BUNDLE_TYPE = "PrescriptionRecord";
    private static final Logger log = LoggerFactory.getLogger(RxExchangeService.class);

    private final RxExchangeRepository repo;
    private final SignedRxLines signedRx;
    private final SignedConsults consults;
    private final SignedRxPdf pdfs;
    private final VisitEncounters encounters;
    private final PatientDemographics patients;
    private final PractitionerRecords practitioners;
    private final HealthIds healthIds;
    private final ConsentRegistry consent;
    private final TenantContext tenantContext;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final HieTransport transport;

    RxExchangeService(RxExchangeRepository repo, SignedRxLines signedRx, SignedConsults consults, SignedRxPdf pdfs, VisitEncounters encounters,
                      PatientDemographics patients, PractitionerRecords practitioners, HealthIds healthIds, ConsentRegistry consent, TenantContext tenantContext,
                      TenantScope tenantScope, ClinicClock clock, AuditService audit, EventPublisher events, HieTransport transport) {
        this.repo = repo;
        this.signedRx = signedRx;
        this.consults = consults;
        this.pdfs = pdfs;
        this.encounters = encounters;
        this.patients = patients;
        this.practitioners = practitioners;
        this.healthIds = healthIds;
        this.consent = consent;
        this.tenantContext = tenantContext;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.transport = transport;
    }

    @Override
    @Transactional
    public void onSigned(UUID prescriptionId, UUID queueEntryId) {
        UUID tenant = tenantContext.current();
        SignedRxLines.Signed rx = signedRx.signed(queueEntryId).filter(s -> s.prescriptionId().equals(prescriptionId)).orElse(null);
        if (rx == null) return; // not signed (or not this prescription): nothing is generated
        // DEC-33: ABHA is opt-in and off by default; a patient with no ABHA gets no bundle and nothing is sent
        if (!healthIds.abdmEnabled() || healthIds.facilityHfrId().isEmpty() || healthIds.ofPatient(rx.patientId()).abhaNumber() == null) return;
        UUID careContext = encounters.forVisit(queueEntryId).map(VisitEncounters.Encounter::encounterId).orElse(null);
        if (careContext == null) return;
        String skip = repo.optedOut(tenant, rx.patientId()) ? "hie-opt-out" : consent.isGranted(rx.patientId(), ConsentRegistry.Purpose.DATA_PROCESSING) ? null : "no-consent";
        boolean added = repo.insert(tenant, prescriptionId, queueEntryId, rx.patientId(), careContext, skip == null ? "pending" : "skipped", skip, clock.now());
        if (added && skip != null) auditSkip(tenant, prescriptionId, skip);
    }

    @Override
    @Transactional(readOnly = true)
    public String shareState(UUID prescriptionId) {
        String status = repo.status(tenantContext.current(), prescriptionId);
        return status == null ? null : switch (status) {
            case "sent" -> "shared";
            case "skipped", "dead" -> "not_shared";
            default -> "queued";
        };
    }

    /** One pass for one tenant: not itself transactional, the send must not hold a connection. Returns how many submissions were acknowledged. */
    int runTenant(UUID tenant) {
        Instant now = clock.now();
        List<Submission> due = tenantScope.run(tenant, () -> repo.claim(tenant, now, now.plus(LEASE), MAX_ATTEMPTS, BATCH));
        int sent = 0;
        for (Submission s : due) {
            try {
                Prepared p = tenantScope.run(tenant, () -> prepare(tenant, s));
                if (p == null) continue; // skipped
                Ack ack;
                try {
                    ack = transport.send(p.message());
                } catch (RuntimeException e) {
                    ack = Ack.failed("transport-error-" + e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
                Ack result = ack;
                if (tenantScope.run(tenant, () -> record(tenant, s, p, result))) sent++;
            } catch (RuntimeException e) {
                log.warn("rx exchange submission {} not processed ({}); it is retried after its lease", s.id(), e.getClass().getSimpleName()); // log-phi-ok: ids and exception class only
            }
        }
        return sent;
    }

    record Prepared(Message message, String bundleSha256) {
    }

    /** The link message for one claimed submission, or null when it is skipped. Every gate of {@link #onSigned} is checked again, then the bundle is built and checked. */
    @Transactional // joins the TenantScope transaction the caller opened; the marker keeps the repository call provably inside one
    Prepared prepare(UUID tenant, Submission s) {
        Instant now = clock.now();
        if (repo.optedOut(tenant, s.patientId())) return skip(tenant, s, "hie-opt-out", now);
        if (!consent.isGranted(s.patientId(), ConsentRegistry.Purpose.DATA_PROCESSING)) return skip(tenant, s, "no-consent", now);
        String hfr = healthIds.abdmEnabled() ? healthIds.facilityHfrId().orElse(null) : null;
        if (hfr == null) return skip(tenant, s, "not-connected", now);
        HealthIds.PatientIds ids = healthIds.ofPatient(s.patientId());
        if (ids.abhaNumber() == null) return skip(tenant, s, "no-abha", now);
        SignedConsults.Prescription rx = consults.prescriptionForVisit(s.queueEntryId()).orElse(null);
        if (rx == null || rx.lines().isEmpty() || !s.prescriptionId().equals(rx.prescriptionId())) return skip(tenant, s, "superseded", now); // revoked, no longer signed, or the visit was re-prescribed
        if (!rx.sensitivity().isEmpty()) return skip(tenant, s, "sensitive", now); // a labelled prescription is shared only on the patient's own consent request
        PatientDemographics.Demographics d = patients.find(s.patientId()).orElse(null);
        VisitEncounters.Encounter v = encounters.forVisit(s.queueEntryId()).orElse(null);
        PractitionerRecords.Practitioner prescriber = rx.prescriberId() == null ? null : practitioners.find(Set.of(rx.prescriberId())).stream().findFirst().orElse(null);
        if (d == null || v == null || prescriber == null) return skip(tenant, s, "superseded", now);
        boolean hasHpr = prescriber.hprId() != null && !prescriber.hprId().isBlank();
        boolean hasRegistration = prescriber.registrationNo() != null && !prescriber.registrationNo().isBlank();
        if (!hasHpr && !hasRegistration) return skip(tenant, s, "no-practitioner-id", now);
        if (!hasHpr && s.attempts() <= 1) warnHprMissing(tenant, s, prescriber.id()); // the registration number goes into the bundle instead

        SignedRxPdf.Pdf pdf = pdfs.signedPdf(tenant, s.queueEntryId()).orElse(null);
        if (pdf == null) return skip(tenant, s, "superseded", now);
        ConsultFhir.Consult c = new ConsultFhir.Consult(new ConsultFhir.Facility(tenant, repo.clinicName(tenant), hfr),
                new ConsultFhir.Patient(d.id(), d.mrn(), d.name(), d.gender(), d.dob(), ids.abhaNumber(), ids.abhaAddress()),
                new ConsultFhir.Encounter(v.encounterId(), v.status(), v.startedAt(), null), null,
                new ConsultFhir.Prescription(rx.prescriberId(), rx.signedAt(), rx.lines().stream().map(l -> new ConsultFhir.RxLine(l.id(), l.drugName(), l.brandName(),
                        l.dosage(), l.sigPattern(), l.frequency(), l.duration(), l.route(), l.instructions(), l.quantity(), l.quantityUnit())).toList(), rx.sensitivity()),
                List.of(new ConsultFhir.Practitioner(prescriber.id(), prescriber.name(), prescriber.hprId(), prescriber.registrationNo())));
        ObjectNode bundle = FhirMapper.prescriptionRecord(c, pdf.bytes());
        if (!FhirMapper.checkPrescriptionRecord(bundle).isEmpty()) return skip(tenant, s, "bundle-invalid", now);

        String sha = sha256(bundle.toString());
        if (s.bundleSha256() == null) { // first time a bundle exists for this prescription (a retry rebuilds it but announces it once)
            events.publish(tenant, DomainEventType.EXCHANGE_CARE_CONTEXT_BUNDLE_READY, s.prescriptionId(), Map.of("careRef", s.careContext(), "bundleType", BUNDLE_TYPE));
        }
        repo.setBundleHash(tenant, s.id(), sha, now);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.putObject("careContext").put("referenceNumber", s.careContext().toString()).put("display", "Prescription").put("status", "final")
                .putArray("hiTypes").add(HiType.PRESCRIPTION.abdm);
        body.put("hfrId", hfr).put("abhaNumber", ids.abhaNumber()).put("bundleType", BUNDLE_TYPE).put("bundleSha256", sha);
        if (ids.abhaAddress() != null) body.put("abhaAddress", ids.abhaAddress());
        return new Prepared(new Message(tenant, "abdm", "application/json", s.careContext().toString(), body.toString()), sha);
    }

    @Transactional
    Prepared skip(UUID tenant, Submission s, String reason, Instant now) {
        repo.markSkipped(tenant, s.id(), reason, now);
        auditSkip(tenant, s.prescriptionId(), reason);
        return null;
    }

    /** true when acknowledged. */
    @Transactional
    boolean record(UUID tenant, Submission s, Prepared p, Ack ack) {
        Instant now = clock.now();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("prescriptionId", s.prescriptionId());
        after.put("attempts", s.attempts());
        after.put("bundleSha256", p.bundleSha256());
        if (ack.accepted()) {
            repo.markSent(tenant, s.id(), ack.reference(), now);
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.rx_submission_sent", "prescription", s.prescriptionId(), null, after);
            return true;
        }
        boolean dead = s.attempts() >= MAX_ATTEMPTS;
        long minutes = Math.min(BACKOFF_CAP.toMinutes(), BACKOFF.toMinutes() << Math.min(20, Math.max(0, s.attempts() - 1)));
        String error = ack.error() == null ? "not-acknowledged" : ack.error().length() > 80 ? ack.error().substring(0, 80) : ack.error();
        repo.markFailed(tenant, s.id(), error, now.plus(Duration.ofMinutes(minutes)), dead, now);
        if (dead) {
            after.put("error", error);
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.rx_submission_dead", "prescription", s.prescriptionId(), null, after);
        }
        return false;
    }

    private void auditSkip(UUID tenant, UUID prescriptionId, String reason) {
        audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.rx_submission_skipped", "prescription", prescriptionId, null, Map.of("reason", reason));
    }

    /** The owner's warning: the prescriber has no verified HPR id, so the bundle names the council registration number. Ids only. */
    private void warnHprMissing(UUID tenant, Submission s, UUID prescriberId) {
        log.warn("rx exchange: prescriber {} has no HPR id; the registration number is used (prescription {})", prescriberId, s.prescriptionId()); // log-phi-ok: ids only
        audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.rx_prescriber_hpr_missing", "staff", prescriberId, null,
                Map.of("prescriptionId", s.prescriptionId()));
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
