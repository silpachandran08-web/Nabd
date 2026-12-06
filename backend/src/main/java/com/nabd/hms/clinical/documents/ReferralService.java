package com.nabd.hms.clinical.documents;

import com.nabd.hms.clinical.ClinicalAuthority;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.queue.api.VisitReferrals;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.clinical.documents.ClinicalDocumentModels.CreateRequest;
import static com.nabd.hms.clinical.documents.ClinicalDocumentModels.DocumentResponse;
import static com.nabd.hms.clinical.documents.ClinicalDocumentModels.VisitInfo;
import static com.nabd.hms.clinical.documents.ReferralModels.PendingReferral;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralIn;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralRequest;
import static com.nabd.hms.clinical.documents.ReferralModels.ReferralResponse;

/**
 * CLN-013: "Refer to specialty". One transaction issues the referral letter (the existing DOC-030 document, so the
 * licence rule and the immutable header apply), opens a linked leg in the target department's queue (same encounter,
 * parent = this leg) for 'today', and records the referral. 'later' records it for the desk instead (no slot exists yet).
 */
@Service
public class ReferralService {

    private final ReferralRepository repo;
    private final ClinicalDocumentRepository docs;
    private final ClinicalDocumentService documents;
    private final ClinicalAuthority clinicalAuthority;
    private final VisitReferrals visits;
    private final AuditService auditService;
    private final EventPublisher events;
    private final ActorDirectory actors;

    ReferralService(ReferralRepository repo, ClinicalDocumentRepository docs, ClinicalDocumentService documents, ClinicalAuthority clinicalAuthority,
                    VisitReferrals visits, AuditService auditService, EventPublisher events, ActorDirectory actors) {
        this.repo = repo;
        this.docs = docs;
        this.documents = documents;
        this.clinicalAuthority = clinicalAuthority;
        this.visits = visits;
        this.auditService = auditService;
        this.events = events;
        this.actors = actors;
    }

    @Transactional
    public ReferralResponse create(UUID tenantId, UUID staffId, boolean callerCanApprove, String ip, UUID queueEntryId, ReferralRequest req) {
        VisitInfo visit = docs.findVisit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        String refusal = clinicalAuthority.refusal(tenantId, visit.doctorId(), staffId, callerCanApprove);
        if (ClinicalAuthority.NOT_PRESCRIBER.equals(refusal)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not-prescriber", "Prescriber only",
                    "Only the doctor on this visit, or a clinician with approval rights, can refer this patient.");
        }
        if (refusal != null) {
            throw ClinicalAuthority.forbidden(refusal, "refer this patient");
        }
        String department = repo.departmentName(tenantId, req.toDepartmentId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "department-not-found", "Department not found", "That department doesn't exist in this clinic."));
        boolean today = "today".equals(req.when());
        // 'later' has no queue leg to validate the doctor, so check here: must be a clinician of this clinic.
        if (!today && req.toDoctorId() != null && !actors.findActor(tenantId, req.toDoctorId()).map(a -> a.clinician()).orElse(false)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "doctor-not-found", "Doctor not found", "That doctor doesn't exist in this clinic.");
        }
        String urgency = req.urgency() == null ? "routine" : req.urgency();
        String reason = req.reason().strip();

        // 'today' first: a 409 NO_DOCTOR_ON_DUTY must leave no letter behind (the whole transaction rolls back either way).
        VisitReferrals.Leg leg = today ? visits.openReferredLeg(tenantId, staffId, queueEntryId, req.toDepartmentId(), req.toDoctorId(), reason) : null;
        UUID toDoctor = leg != null ? leg.doctorId() : req.toDoctorId();

        Map<String, String> body = new LinkedHashMap<>();
        String doctorName = toDoctor == null ? null : actors.findActor(tenantId, toDoctor).map(a -> a.name()).orElse(null);
        body.put("referredTo", doctorName == null ? department : doctorName + ", " + department);
        body.put("department", department);
        body.put("reason", reason);
        DocumentResponse letter = documents.create(tenantId, staffId, queueEntryId, new CreateRequest(ClinicalDocumentRules.REFERRAL, body));
        documents.issue(tenantId, staffId, callerCanApprove, ip, letter.id());

        UUID id = repo.insert(tenantId, visit.patientId(), queueEntryId, letter.id(), req.toDepartmentId(), toDoctor, req.when(), urgency, reason,
                leg == null ? null : leg.queueEntryId(), staffId);

        Map<String, Object> data = new HashMap<>();
        data.put("referralId", id);
        data.put("toDepartmentId", req.toDepartmentId());
        if (toDoctor != null) data.put("toDoctorId", toDoctor);
        if (leg != null) data.put("newQueueEntryId", leg.queueEntryId());
        events.publish(tenantId, DomainEventType.REFERRAL_CREATED, id, data);

        var actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        // ids and codes only: the reason is clinical text and stays in the referral row and the letter.
        auditService.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, "clinical.referral.created", "referral", id, null,
                Map.of("fromQueueEntryId", queueEntryId.toString(), "toDepartmentId", req.toDepartmentId().toString(), "when", req.when(), "urgency", urgency));
        return new ReferralResponse(id, letter.id(), leg == null ? null : leg.queueEntryId(), null, leg == null ? null : leg.tokenNumber(), leg == null ? null : leg.doctorId());
    }

    /** The referral that brought this visit, with its letter; empty when the visit did not come from a referral. */
    @Transactional
    public Optional<ReferralIn> incoming(UUID tenantId, UUID queueEntryId) {
        return repo.incomingFor(tenantId, queueEntryId).map(r -> new ReferralIn(r.id(), r.fromQueueEntryId(), r.reason(), r.urgency(),
                documents.get(tenantId, r.documentId())));
    }

    @Transactional
    public List<PendingReferral> pendingLater(UUID tenantId) {
        return repo.pendingLater(tenantId);
    }
}
