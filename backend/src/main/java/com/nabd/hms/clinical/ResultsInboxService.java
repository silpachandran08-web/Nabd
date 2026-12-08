package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.ResultsInboxDtos;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.api.LabReleasedResults;
import com.nabd.hms.organization.dpa.SimplePdf;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import com.nabd.hms.shared.FileStore;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-015: the doctor's results inbox. A released lab result (lab.result.validated.v1) files one row per ordering doctor; an outside report
 * attached to a visit (kind outside_report) files one for the patient's last treating doctor. The doctor reviews, or acknowledges a critical
 * value with a read-back (the lab's alert, PHL-050, is closed through lab.api so its escalation stops), puts it on the next visit's agenda,
 * or messages the patient through a secure link whose WhatsApp text names nothing (the existing secure_link notice).
 * Who sees what: a doctor sees their own rows; clinical:approve sees the clinic's.
 */
@Service
@Transactional
public class ResultsInboxService {

    static final int MAX_PAGE = 50;
    private static final Set<String> FILTERS = Set.of("new", "critical", "all");

    private final ResultsInboxRepository repo;
    private final LabReleasedResults lab;
    private final ClinicalAuthority authority;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final FileStore files;
    private final SecureDocumentLinks links;
    private final NotificationPort notifications;
    private final ClinicalReadScope scopes;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ResultsInboxService.class);

    ResultsInboxService(ResultsInboxRepository repo, LabReleasedResults lab, ClinicalAuthority authority, TenantContext tenantContext, ClinicClock clock,
                        AuditService audit, ActorDirectory actors, EventPublisher events, FileStore files, SecureDocumentLinks links, NotificationPort notifications, ClinicalReadScope scopes) {
        this.scopes = scopes;
        this.repo = repo;
        this.lab = lab;
        this.authority = authority;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.files = files;
        this.links = links;
        this.notifications = notifications;
    }

    // ------------------------------------------------------------------ filing (consumer and upload)

    /** The lab stores N, H, L, HH, LL, C, A or nothing; the inbox shows three states. A result with no reference band is shown as normal: nothing flagged it. */
    static String flagOf(String labFlag) {
        if (labFlag == null || "N".equals(labFlag)) return "normal";
        return "C".equals(labFlag) || "HH".equals(labFlag) || "LL".equals(labFlag) ? "critical" : "abnormal";
    }

    /** At-least-once safe: a result already filed for its doctor is left as it is. A result whose order has no doctor is not filed (the lab's alert goes to the owners). */
    @Transactional
    public int onLabResultsReleased(Collection<UUID> resultIds) {
        UUID tenantId = tenantContext.current();
        int filed = 0;
        for (LabReleasedResults.Released r : lab.released(tenantId, resultIds)) {
            if (r.orderingDoctorId() == null) {
                // Opus #11: not silent. The lab's own escalation (PHL-050) still runs for a critical; this is the count an operator can alert on. No PHI.
                if ("critical".equals(flagOf(r.flag()))) log.warn("results inbox: a critical result has no ordering doctor and was not filed (tenant {})", tenantId);
                continue;
            }
            String flag = flagOf(r.flag());
            Instant due = "critical".equals(flag) ? lab.criticalClock(tenantId, r.resultId()).map(LabReleasedResults.CriticalClock::ackDeadline).orElse(null) : null;
            String value = r.value() == null ? null : (r.unit() == null || r.unit().isBlank() ? r.value() : r.value() + " " + r.unit());
            if (repo.insert(tenantId, r.patientId(), "lab", r.resultId(), r.orderingDoctorId(), flag, r.testName(), value, r.releasedAt(), due) != null) filed++;
        }
        return filed;
    }

    /** An outside report filed on a visit: the patient's last treating doctor reviews it. Joins the caller's transaction. */
    void onOutsideReport(UUID patientId, UUID attachmentId) {
        UUID tenantId = tenantContext.current();
        UUID doctor = repo.lastTreatingDoctor(tenantId, patientId);
        if (doctor == null) return;
        repo.insert(tenantId, patientId, "upload", attachmentId, doctor, "normal", "Outside report", null, clock.now(), null);
    }

    // ------------------------------------------------------------------ list

    @Transactional(readOnly = true)
    public ResultsInboxDtos.Page list(ReadScope scope, boolean seesAll, String filter, String cursor, int limit) {
        String f = filter == null ? "new" : filter;
        if (!FILTERS.contains(f)) throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "filter must be new, critical or all.");
        int n = Math.max(1, Math.min(limit, MAX_PAGE));
        UUID doctor = seesAll ? null : scope.staffId();
        long[] after = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                ByteBuffer b = ByteBuffer.wrap(Base64.getUrlDecoder().decode(cursor));
                after = new long[]{b.getInt(), b.getLong()};
                afterId = new UUID(b.getLong(), b.getLong());
            } catch (RuntimeException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "That page cursor is not valid.");
            }
        }
        List<ResultsInboxRepository.Listed> rows = repo.list(scope.tenantId(), doctor, f, after, afterId, n + 1);
        boolean more = rows.size() > n;
        List<ResultsInboxRepository.Listed> page = more ? rows.subList(0, n) : rows;
        String next = null;
        if (more) {
            ResultsInboxRepository.Listed last = page.get(page.size() - 1);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(28).putInt(last.rk()).putLong(last.ord())
                    .putLong(last.item().id().getMostSignificantBits()).putLong(last.item().id().getLeastSignificantBits()).array());
        }
        List<ResultsInboxRepository.PatientCount> counted = scopes.permitted(scope, repo.countsByPatient(scope.tenantId(), doctor), ResultsInboxRepository.PatientCount::patientId);
        return new ResultsInboxDtos.Page(page.stream().map(ResultsInboxRepository.Listed::item).toList(), next,
                counted.stream().mapToInt(ResultsInboxRepository.PatientCount::newCount).sum(),
                counted.stream().mapToInt(ResultsInboxRepository.PatientCount::criticalCount).sum());
    }

    // ------------------------------------------------------------------ acknowledge

    /**
     * 404 for a row that is not the caller's (unless clinical:approve); 409 ALREADY_ACKNOWLEDGED once reviewed. A critical value is closed only as
     * critical_acknowledged with a read-back; the licence rule (registered clinician, in-date licence) is the same as for signing.
     */
    @Transactional
    public ResultsInboxDtos.AcknowledgeResponse acknowledge(UUID staffId, boolean canApprove, String ip, UUID id, ResultsInboxDtos.AcknowledgeRequest req) {
        UUID tenantId = tenantContext.current();
        ResultsInboxRepository.Row row = visible(tenantId, staffId, canApprove, id);
        if (!"new".equals(row.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-acknowledged", "Already acknowledged", "This result was already reviewed.", Map.of("code", "ALREADY_ACKNOWLEDGED"));
        }
        boolean critical = "critical".equals(row.flag());
        String readBack = req.readBack() == null ? "" : req.readBack().strip();
        if (critical && !"critical_acknowledged".equals(req.outcome())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "critical-needs-read-back", "Read-back needed", "A critical value is acknowledged with a read-back, not just marked reviewed.");
        }
        if (!critical && "critical_acknowledged".equals(req.outcome())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "not-critical", "Not a critical value", "Only a critical result is acknowledged; mark this one reviewed.");
        }
        if (critical && readBack.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "critical-needs-read-back", "Read-back needed", "Type the value as you read it back before acknowledging.");
        }
        ClinicalAuthority.Licence licence = authority.require(tenantId, row.doctorId(), staffId, canApprove, "acknowledge a result");
        Instant now = clock.now();
        boolean addToNext = Boolean.TRUE.equals(req.addToNextVisit());
        repo.review(tenantId, id, req.outcome(), staffId, now, licence.registrationNo(), critical ? readBack : null, addToNext);
        if (critical && "lab".equals(row.sourceKind())) {
            lab.acknowledgeCritical(tenantId, staffId, ip, row.sourceId(), readBack); // stops the escalation; false = the lab's alert was already closed
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", req.outcome());
        after.put("licenceNo", licence.registrationNo());
        after.put("addToNextVisit", addToNext);
        if (critical) after.put("readBackRecorded", true); // the text itself is in result_reviews, not the audit trail
        record(tenantId, staffId, ip, critical ? "clinical.result_critical_acknowledged" : "clinical.result_reviewed", id, Map.of("status", "new"), after);
        events.publish(tenantId, DomainEventType.CLINICAL_RESULT_ACKNOWLEDGED, id, Map.of("reviewId", id.toString(), "sourceId", row.sourceId().toString(), "outcome", req.outcome()));
        return new ResultsInboxDtos.AcknowledgeResponse(req.outcome(), now);
    }

    // ------------------------------------------------------------------ message the patient

    /**
     * The doctor's text becomes a PDF behind the patient's OTP-protected secure link; the WhatsApp body is the existing secure_link notice
     * (first name and link, nothing about a result). 409 NO_CONSENT when the patient cannot be messaged.
     */
    @Transactional
    public ResultsInboxDtos.MessageResponse message(UUID staffId, boolean canApprove, String ip, UUID id, ResultsInboxDtos.MessageRequest req) {
        UUID tenantId = tenantContext.current();
        ResultsInboxRepository.Row row = visible(tenantId, staffId, canApprove, id);
        String text = req.text().strip();
        if (text.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Write the message first.");
        if (!links.canReceiveLinks(row.patientId())) throw noConsent();
        ActorDirectory.Actor doctor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        byte[] pdf = SimplePdf.render(List.of("# Message from your doctor", "", doctor.name(), "", text));
        UUID fileId = files.storeGenerated(staffId, "lab_report", "application/pdf", pdf, row.patientId(), null);
        SecureDocumentLinks.CardLink link = links.issueFileLink(staffId, fileId, row.patientId()).orElseThrow(ResultsInboxService::noConsent);
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.SECURE_LINK, "result_review", id, row.patientId(), null,
                req.lang(), List.of(link.firstName(), link.url()), null, null, null, "result-message:" + id + ":" + fileId));
        if ("BLOCKED".equals(out.status())) throw noConsent(); // the throw undoes the file and the link too
        repo.messaged(tenantId, id, clock.now());
        record(tenantId, staffId, ip, "clinical.result_messaged", id, Map.of(), Map.of("linkId", link.linkId().toString())); // ids only: the text is behind the link
        return new ResultsInboxDtos.MessageResponse(out.requestId());
    }

    private static ApiException noConsent() {
        return new ApiException(HttpStatus.CONFLICT, "no-consent", "Cannot message this patient", "The patient has no phone, is not active or has not agreed to be messaged.",
                Map.of("code", "NO_CONSENT"));
    }

    // ------------------------------------------------------------------ summary agenda

    @Transactional(readOnly = true)
    public List<ResultsInboxDtos.AgendaItem> agenda(UUID tenantId, UUID patientId, UUID queueEntryId) {
        return repo.agenda(tenantId, patientId, queueEntryId);
    }

    private ResultsInboxRepository.Row visible(UUID tenantId, UUID staffId, boolean canApprove, UUID id) {
        ResultsInboxRepository.Row row = repo.lock(tenantId, id).orElseThrow(ApiException::notFound);
        if (!canApprove && !staffId.equals(row.doctorId())) throw ApiException.notFound(); // not their result: indistinguishable from a missing one
        return row;
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID id, Map<String, Object> before, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, action, "result_review", id, before, after);
    }
}
