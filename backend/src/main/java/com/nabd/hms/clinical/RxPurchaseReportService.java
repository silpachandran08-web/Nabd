package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxPurchaseDtos.Aggregate;
import com.nabd.hms.clinical.dto.RxPurchaseDtos.Question;
import com.nabd.hms.clinical.dto.RxPurchaseDtos.Recorded;
import com.nabd.hms.clinical.dto.RxPurchaseDtos.Report;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.ConsentRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * CLN-027 (PHR-11, CEO-25): capture-only adherence aid. The answer is recorded only while the patient's newest adherence_aid consent
 * is a grant (409 NO_CONSENT otherwise). It is shown to the doctor and counted in aggregate for the owner; it is never exported, never
 * put in an event with the place, and never shared with a pharmacy.
 */
@Service
@Transactional
public class RxPurchaseReportService {

    private final RxPurchaseReportRepository repo;
    private final ConsentRegistry consent;
    private final TenantContext tenant;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final ClinicClock clock;

    RxPurchaseReportService(RxPurchaseReportRepository repo, ConsentRegistry consent, TenantContext tenant, AuditService audit, ActorDirectory actors,
                            EventPublisher events, ClinicClock clock) {
        this.repo = repo;
        this.consent = consent;
        this.tenant = tenant;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.clock = clock;
    }

    /** Repeating the recorded answer changes, audits and publishes nothing; a different answer replaces it (the patient corrected themselves). */
    public Recorded record(UUID staffId, String ip, UUID prescriptionId, String bought, String where, String source) {
        if (!"desk".equals(source)) {
            // staff must not label their own entry as the patient's own WhatsApp answer; the bot writes through its own service route
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid source", "A staff entry is recorded with source desk.");
        }
        if ("none".equals(bought) && where != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid answer", "Nothing was bought, so there is no place to record.");
        }
        UUID t = tenant.current();
        RxPurchaseReportRepository.Rx rx = repo.findRx(t, prescriptionId).orElseThrow(ApiException::notFound);
        if (!"signed".equals(rx.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_SIGNED", "Prescription not signed", "Only a signed prescription can be asked about.");
        }
        if (!consent.isGranted(rx.patientId(), ConsentRegistry.Purpose.ADHERENCE_AID)) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_CONSENT", "No adherence consent", "The patient has not agreed to this question.");
        }
        Optional<Report> existing = repo.find(t, prescriptionId);
        if (existing.isPresent() && existing.get().bought().equals(bought) && java.util.Objects.equals(existing.get().where(), where)
                && existing.get().source().equals(source)) {
            return new Recorded(existing.get().recordedAt());
        }
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        var at = repo.upsert(t, prescriptionId, rx.patientId(), bought, where, source, staffId);
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, "prescription.purchase_reported", "prescription", prescriptionId, null,
                Map.of("bought", bought, "source", source));
        events.publish(t, DomainEventType.RX_PURCHASE_REPORTED, prescriptionId, Map.of("tenantId", t, "prescriptionId", prescriptionId, "bought", bought));
        return new Recorded(at);
    }

    /** The desk question: askable only with a signed prescription from an earlier visit and the patient's adherence consent. */
    @Transactional(readOnly = true)
    public Question question(UUID patientId) {
        UUID t = tenant.current();
        if (!consent.isGranted(patientId, ConsentRegistry.Purpose.ADHERENCE_AID)) {
            return new Question(false, null, null, null);
        }
        return repo.lastSignedRx(t, patientId, null)
                .map(rx -> new Question(true, rx.id(), rx.signedAt(), repo.find(t, rx.id()).orElse(null)))
                .orElse(new Question(false, null, null, null));
    }

    /** What the doctor sees beside last medicines; null without consent (a withdrawn consent hides what was captured) or without an answer. */
    @Transactional(readOnly = true)
    public Report lastForSummary(UUID patientId, UUID currentQueueEntryId) {
        UUID t = tenant.current();
        if (!consent.isGranted(patientId, ConsentRegistry.Purpose.ADHERENCE_AID)) {
            return null;
        }
        return repo.lastSignedRx(t, patientId, currentQueueEntryId).flatMap(rx -> repo.find(t, rx.id())).orElse(null);
    }

    @Transactional(readOnly = true)
    public Aggregate aggregate(LocalDate from, LocalDate to) {
        UUID t = tenant.current();
        LocalDate hi = to == null ? clock.today(t) : to;
        LocalDate lo = from == null ? hi.minusDays(90) : from;
        if (lo.isAfter(hi)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid period", "from must not be after to.");
        }
        return repo.aggregate(t, lo, hi, clock.zone(t));
    }
}
