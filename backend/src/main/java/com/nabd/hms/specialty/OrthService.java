package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.engagement.api.VisitRecalls;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-055 (ORTH-01/02): the orthopaedic doctor's X-rays-pending-review list and sign-off, and immobilisations (cast, splint) with a planned
 * removal date that feeds the cast-removal-due list, a recall and the specialty.cast_removal.due.v1 event. A sign-off is final: a second one is
 * 409 ALREADY_REVIEWED (an amendment with a reason is not built; see the story report). Physio session blocks use the shared CLN-048 session API.
 */
@Service
public class OrthService {

    static final String MODULE = "specialty_orth";

    @Schema(name = "OrthXrayReviewed")
    public record Reviewed(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reviewedBy,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant reviewedAt) {
    }

    @Schema(name = "OrthPendingXray")
    public record PendingItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID mediaId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID queueEntryId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant attachedAt) {
    }

    @Schema(name = "OrthPendingXrayList")
    public record PendingList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PendingItem> items) {
    }

    @Schema(name = "OrthCastRemoval")
    public record CastItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID queueEntryId,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String site,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String side,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String kind,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate appliedOn,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate removalDueOn) {
    }

    @Schema(name = "OrthCastRemovalList")
    public record CastList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<CastItem> items) {
    }

    private final OrthRepository repo;
    private final SpecialtyFieldsRepository visits;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final VisitRecalls recalls;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;

    OrthService(OrthRepository repo, SpecialtyFieldsRepository visits, SpecialtyService specialties, ClinicalReadScope scopes, VisitRecalls recalls,
                EventPublisher events, PatientRefs refs, AuditService audit, ActorDirectory actors, ClinicClock clock) {
        this.repo = repo;
        this.visits = visits;
        this.specialties = specialties;
        this.scopes = scopes;
        this.recalls = recalls;
        this.events = events;
        this.refs = refs;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
    }

    /** A clinician signs the X-ray off with a short finding. The licence-register check is a pending decision (see the story report). */
    @Transactional
    Reviewed review(Jwt jwt, UUID mediaId, String finding, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        var media = repo.media(tenantId, mediaId).orElseThrow(ApiException::notFound);
        scopes.requireVisit(scope, media.queueEntryId());
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        if (!actor.clinician()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "clinician-only", "CLINICIAN_ONLY", "Only a clinician can sign off an image.", Map.of("code", "CLINICIAN_ONLY"));
        }
        if (!"xray".equals(media.kind())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "not-reviewable", "NOT_REVIEWABLE", "Only an X-ray can be signed off here.", Map.of("code", "NOT_REVIEWABLE"));
        }
        Instant now = clock.now();
        if (media.reviewedAt() != null || !repo.markReviewed(tenantId, mediaId, scope.staffId(), now, finding.strip())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-reviewed", "ALREADY_REVIEWED",
                    "This image is already signed off. Add an amendment with a reason instead.", Map.of("code", "ALREADY_REVIEWED"));
        }
        record(tenantId, actor, ip, "visit_media.reviewed", "visit_media", mediaId, Map.of("reviewed", true, "findingChars", finding.strip().length()));
        return new Reviewed(scope.staffId(), now);
    }

    @Transactional(readOnly = true)
    PendingList pendingXrays(Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        var rows = scopes.permitted(scope, repo.pendingXrays(scope.tenantId()), OrthRepository.PendingXray::patientId);
        return new PendingList(rows.stream().map(r -> new PendingItem(r.mediaId(), r.patientId(), r.patientName(), r.queueEntryId(), r.attachedAt())).toList());
    }

    @Transactional
    UUID addImmobilisation(Jwt jwt, UUID queueEntryId, String site, String side, String kind, String mechanism, String classification,
                           LocalDate appliedOn, LocalDate removalDueOn, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        if (removalDueOn.isBefore(appliedOn)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "removal-before-applied", "REMOVAL_BEFORE_APPLIED",
                    "The planned removal date cannot be before the day the cast was applied.", Map.of("code", "REMOVAL_BEFORE_APPLIED"));
        }
        var visit = visits.visit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        UUID id = repo.insertImmobilisation(tenantId, visit.patientId(), queueEntryId, site.strip(), side, kind, blankToNull(mechanism), blankToNull(classification),
                appliedOn, removalDueOn, scope.staffId());
        record(tenantId, actor, ip, "immobilisation.recorded", "immobilisations", id,
                Map.of("queueEntryId", queueEntryId.toString(), "kind", kind, "removalDueOn", removalDueOn.toString()));
        events.publish(tenantId, DomainEventType.SPECIALTY_CAST_REMOVAL_DUE, id,
                Map.of("tenantId", tenantId, "immobilisationId", id, "patientRef", refs.refFor(visit.patientId()), "dueOn", removalDueOn.toString()));
        // the recall (COM-052 rules) is the visit doctor's to set; another doctor's save still lands on the cast-removal list
        long inDays = ChronoUnit.DAYS.between(clock.clinicDate(tenantId), removalDueOn);
        if (scope.staffId().equals(visit.doctorId()) && inDays >= 1 && inDays <= 730) {
            recalls.setFollowUp(tenantId, scope.staffId(), jwt, queueEntryId, (int) inDays, "cast_removal");
        }
        return id;
    }

    @Transactional
    LocalDate markRemoved(Jwt jwt, UUID id, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        if (!repo.exists(tenantId, id)) throw ApiException.notFound();
        UUID patientId = repo.openPatient(tenantId, id).orElse(null);
        if (patientId == null) throw new ApiException(HttpStatus.CONFLICT, "already-removed", "ALREADY_REMOVED", "This cast is already marked removed.", Map.of("code", "ALREADY_REMOVED"));
        scopes.requirePatient(scope, patientId);
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        LocalDate on = clock.clinicDate(tenantId);
        repo.markRemoved(tenantId, id, on);
        record(tenantId, actor, ip, "immobilisation.removed", "immobilisations", id, Map.of("removedOn", on.toString()));
        return on;
    }

    @Transactional(readOnly = true)
    CastList castRemovals(Jwt jwt, LocalDate from, LocalDate to) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        LocalDate start = from == null ? clock.clinicDate(tenantId) : from;
        LocalDate end = to == null ? start.plusDays(14) : to;
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) > 366) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "range-invalid", "RANGE_INVALID", "Pick a range of at most a year, with from before to.", Map.of("code", "RANGE_INVALID"));
        }
        var rows = scopes.permitted(scope, repo.castRemovals(tenantId, start, end), OrthRepository.CastRow::patientId);
        return new CastList(rows.stream().map(r -> new CastItem(r.id(), r.patientId(), r.patientName(), r.queueEntryId(), r.site(), r.side(), r.kind(), r.appliedOn(),
                r.removalDueOn())).toList());
    }

    private void requireEntitled() {
        if (!specialties.entitled(MODULE)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED", "module", MODULE));
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private void record(UUID tenantId, ActorDirectory.Actor actor, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        audit.record(tenantId, "staff", actor.id(), actor.name(), actor.role(), ip, action, entity, id, null, after);
    }
}
