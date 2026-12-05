package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.clinical.api.PregnancyStatusSync;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-056 (GYN-01/02): pregnancy episodes (LMP to working EDD, gestational age, ANC schedule), ultrasound sign-off and the GYN home lists. The
 * pregnancy status the Rx safety rules read is set only through {@link PregnancyStatusSync} (the clinical module is its single writer).
 * Dates are clinic-calendar dates (ClinicClock). The ANC content is a draft awaiting clinical sign-off (see PregnancyMath).
 */
@Service
public class GynService {

    static final String MODULE = "specialty_gyn";
    /** Sanity bound on a typed LMP, not a clinical threshold: more than a year back is a typing error. */
    private static final int MAX_LMP_AGE_DAYS = 365;

    @Schema(name = "GynAncItem")
    public record AncItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate dueFrom,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate dueTo,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"due", "completed", "past_window"}) String status,
                          LocalDate completedOn) {
    }

    @Schema(name = "GynPregnancyEpisode")
    public record EpisodeView(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID episodeId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate lmp,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int cycleDays,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "EDD by Naegele's rule from the LMP and cycle length") LocalDate eddLmp,
                              LocalDate eddScan,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The working EDD every date below is computed from") LocalDate edd,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"lmp", "scan"}, description = "Which EDD is the working one: scan when it was suggested (first trimester, more than 7 days from the LMP EDD) or chosen") String eddSource,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Gestational age in days today; null once the episode is closed") Integer gaDays,
                              Integer gaWeeks, Integer gaRemainderDays,
                              Integer gravida, Integer para,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> riskFlags,
                              String outcome, LocalDate outcomeOn,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AncItem> ancSchedule,
                              @Schema(description = "Version of the ANC content the schedule came from; null when the market has none yet") String scheduleVersion) {
    }

    @Schema(name = "GynPregnancyList")
    public record EpisodeList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<EpisodeView> episodes) {
    }

    @Schema(name = "GynAncOverdueItem")
    public record OverdueItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID itemId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID episodeId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate dueTo,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int daysOverdue) {
    }

    @Schema(name = "GynAncOverdueList")
    public record OverdueList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<OverdueItem> items) {
    }

    @Schema(name = "GynPendingUltrasound")
    public record PendingUltrasound(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID mediaId,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID queueEntryId,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant attachedAt) {
    }

    @Schema(name = "GynPendingUltrasoundList")
    public record PendingList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PendingUltrasound> items) {
    }

    @Schema(name = "GynUltrasoundReviewed")
    public record Reviewed(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reviewedBy,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant reviewedAt) {
    }

    @Schema(name = "GynPregnancyBadge")
    public record Badge(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int gaWeeks,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int gaRemainderDays,
                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate edd) {
    }

    @Schema(name = "GynPregnancyBadgeList")
    public record BadgeList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Badge> items) {
    }

    private final GynRepository repo;
    private final OrthRepository media;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final PregnancyStatusSync pregnancy;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;

    GynService(GynRepository repo, OrthRepository media, SpecialtyService specialties, ClinicalReadScope scopes, PregnancyStatusSync pregnancy,
               EventPublisher events, PatientRefs refs, AuditService audit, ActorDirectory actors, ClinicClock clock) {
        this.repo = repo;
        this.media = media;
        this.specialties = specialties;
        this.scopes = scopes;
        this.pregnancy = pregnancy;
        this.events = events;
        this.refs = refs;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
    }

    @Transactional
    EpisodeView start(Jwt jwt, UUID patientId, LocalDate lmp, Integer cycleDays, LocalDate scanEdd, Integer gravida, Integer para, List<String> riskFlags, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        LocalDate today = clock.clinicDate(tenantId);
        int cycle = cycleDays == null ? PregnancyMath.STANDARD_CYCLE : cycleDays;
        if (lmp.isAfter(today) || ChronoUnit.DAYS.between(lmp, today) > MAX_LMP_AGE_DAYS) {
            throw invalid("LMP_OUT_OF_RANGE", "The last menstrual period must be a past date within the last year.");
        }
        if (scanEdd != null && !scanEdd.isAfter(lmp)) {
            throw invalid("SCAN_EDD_BEFORE_LMP", "The dating scan's due date must be after the last menstrual period.");
        }
        if (repo.hasActive(tenantId, patientId)) throw activeExists();
        LocalDate eddLmp = PregnancyMath.eddByLmp(lmp, cycle);
        boolean scanWins = PregnancyMath.scanReplacesLmp(eddLmp, scanEdd, PregnancyMath.gaDays(eddLmp, today));
        LocalDate working = scanWins ? scanEdd : eddLmp;
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        UUID id;
        try {
            id = repo.insertEpisode(tenantId, patientId, lmp, cycle, eddLmp, scanEdd, working, scanWins ? "scan" : "lmp", gravida, para, flags(riskFlags), scope.staffId());
        } catch (DuplicateKeyException e) {
            throw activeExists();
        }
        String region = clock.region(tenantId);
        String version = PregnancyMath.scheduleVersion(region);
        for (PregnancyMath.AncVisit v : PregnancyMath.schedule(region)) {
            LocalDate from = PregnancyMath.windowStart(working, v);
            LocalDate to = PregnancyMath.windowEnd(working, v);
            repo.insertItem(tenantId, id, v.code(), version, from, to, to.isBefore(today) ? "past_window" : "due");
        }
        pregnancy.set(tenantId, patientId, scope.staffId(), ip, "pregnant", working);
        record(tenantId, actor, ip, "pregnancy_episode.started", id, Map.of("workingEdd", working.toString(), "eddSource", scanWins ? "scan" : "lmp"));
        events.publish(tenantId, DomainEventType.SPECIALTY_PREGNANCY_STARTED, id,
                Map.of("tenantId", tenantId, "patientRef", refs.refFor(patientId), "workingEdd", working.toString()));
        var created = repo.lockEpisode(tenantId, id).orElseThrow(ApiException::notFound);
        return view(tenantId, created, repo.items(tenantId, created.id()), today);
    }

    @Transactional
    EpisodeView update(Jwt jwt, UUID episodeId, LocalDate workingEdd, List<String> riskFlags, String outcome, LocalDate outcomeOn, Boolean lactating, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        GynRepository.Episode ep = repo.lockEpisode(tenantId, episodeId).orElseThrow(ApiException::notFound);
        scopes.requirePatient(scope, ep.patientId());
        if (!"active".equals(ep.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "episode-closed", "EPISODE_CLOSED", "This pregnancy episode is closed.", Map.of("code", "EPISODE_CLOSED"));
        }
        LocalDate today = clock.clinicDate(tenantId);
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        if (Boolean.TRUE.equals(lactating) && !"delivered".equals(outcome)) {
            throw invalid("LACTATING_NEEDS_DELIVERY", "Lactating can only be chosen when the outcome is delivered.");
        }
        if (outcomeOn != null && outcome == null) throw invalid("OUTCOME_DATE_WITHOUT_OUTCOME", "An outcome date needs an outcome.");
        LocalDate working = ep.workingEdd();
        if (workingEdd != null && !workingEdd.equals(ep.workingEdd())) {
            String source = workingEdd.equals(ep.eddLmp()) ? "lmp" : workingEdd.equals(ep.eddScan()) ? "scan" : null;
            if (source == null) {
                throw invalid("EDD_NOT_AN_OPTION", "The working EDD must be the EDD by LMP or the EDD by dating scan.");
            }
            repo.updateWorking(tenantId, episodeId, workingEdd, source);
            for (PregnancyMath.AncVisit v : PregnancyMath.schedule(clock.region(tenantId))) {
                repo.moveItem(tenantId, episodeId, v.code(), PregnancyMath.windowStart(workingEdd, v), PregnancyMath.windowEnd(workingEdd, v));
            }
            working = workingEdd;
            record(tenantId, actor, ip, "pregnancy_episode.edd_chosen", episodeId, Map.of("workingEdd", workingEdd.toString(), "eddSource", source));
        }
        if (riskFlags != null) {
            repo.updateFlags(tenantId, episodeId, flags(riskFlags));
            record(tenantId, actor, ip, "pregnancy_episode.risk_flags_changed", episodeId, Map.of("count", flags(riskFlags).size()));
        }
        if (outcome != null) {
            LocalDate on = outcomeOn == null ? today : outcomeOn;
            if (on.isAfter(today) || on.isBefore(ep.lmp())) {
                throw invalid("OUTCOME_DATE_INVALID", "The outcome date cannot be in the future or before the last menstrual period.");
            }
            repo.close(tenantId, episodeId, outcome, on);
            pregnancy.set(tenantId, ep.patientId(), scope.staffId(), ip, Boolean.TRUE.equals(lactating) ? "lactating" : "not_pregnant", null);
            record(tenantId, actor, ip, "pregnancy_episode.closed", episodeId, Map.of("outcome", outcome, "lactating", Boolean.TRUE.equals(lactating)));
        } else if (!working.equals(ep.workingEdd())) {
            pregnancy.set(tenantId, ep.patientId(), scope.staffId(), ip, "pregnant", working);
        }
        var updated = repo.lockEpisode(tenantId, episodeId).orElseThrow(ApiException::notFound);
        return view(tenantId, updated, repo.items(tenantId, updated.id()), today);
    }

    @Transactional(readOnly = true)
    EpisodeList episodes(Jwt jwt, UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        UUID tenantId = scope.tenantId();
        LocalDate today = clock.clinicDate(tenantId);
        List<EpisodeView> out = new java.util.ArrayList<>(); // loop, not a lambda: the tenancy rule wants repo calls inside the transaction method
        for (var e : repo.episodes(tenantId, patientId)) out.add(view(tenantId, e, repo.items(tenantId, e.id()), today));
        return new EpisodeList(out);
    }

    @Transactional(readOnly = true)
    BadgeList badges(Jwt jwt, List<UUID> patientIds) {
        if (patientIds.isEmpty() || patientIds.size() > 100) throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Send between 1 and 100 patient ids.");
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        LocalDate today = clock.clinicDate(tenantId);
        var rows = scopes.permitted(scope, repo.activeFor(tenantId, patientIds), GynRepository.Episode::patientId);
        return new BadgeList(rows.stream().map(e -> {
            int ga = PregnancyMath.gaDays(e.workingEdd(), today);
            return new Badge(e.patientId(), Math.floorDiv(ga, 7), Math.floorMod(ga, 7), e.workingEdd());
        }).toList());
    }

    /** Visits whose window ended at least 7 days ago and are neither completed nor booked as done. */
    @Transactional(readOnly = true)
    OverdueList ancOverdue(Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        LocalDate today = clock.clinicDate(tenantId);
        var rows = scopes.permitted(scope, repo.overdue(tenantId, today.minusDays(PregnancyMath.OVERDUE_DAYS)), GynRepository.OverdueRow::patientId);
        return new OverdueList(rows.stream().map(r -> new OverdueItem(r.itemId(), r.episodeId(), r.patientId(), r.patientName(), r.code(), r.dueTo(),
                (int) ChronoUnit.DAYS.between(r.dueTo(), today))).toList());
    }

    @Transactional
    LocalDate completeItem(Jwt jwt, UUID itemId, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        if (!repo.itemExists(tenantId, itemId)) throw ApiException.notFound();
        UUID[] ids = repo.dueItem(tenantId, itemId).orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "anc-item-not-open", "ANC_ITEM_NOT_OPEN",
                "This ANC visit is already completed or its episode is closed.", Map.of("code", "ANC_ITEM_NOT_OPEN")));
        scopes.requirePatient(scope, ids[1]);
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        LocalDate on = clock.clinicDate(tenantId);
        repo.completeItem(tenantId, itemId, on);
        record(tenantId, actor, ip, "anc_item.completed", itemId, Map.of("episodeId", ids[0].toString(), "completedOn", on.toString()));
        return on;
    }

    @Transactional(readOnly = true)
    PendingList pendingUltrasounds(Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        var rows = scopes.permitted(scope, repo.pendingUltrasounds(scope.tenantId()), GynRepository.UltrasoundRow::patientId);
        return new PendingList(rows.stream().map(r -> new PendingUltrasound(r.mediaId(), r.patientId(), r.patientName(), r.queueEntryId(), r.attachedAt())).toList());
    }

    /** A clinician signs the ultrasound off once, with a short finding (same final sign-off rule as the X-ray in CLN-055). */
    @Transactional
    Reviewed reviewUltrasound(Jwt jwt, UUID mediaId, String finding, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        requireEntitled();
        UUID tenantId = scope.tenantId();
        var m = media.media(tenantId, mediaId).orElseThrow(ApiException::notFound);
        scopes.requireVisit(scope, m.queueEntryId());
        ActorDirectory.Actor actor = actors.findActor(tenantId, scope.staffId()).orElseThrow(ApiException::notFound);
        if (!actor.clinician()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "clinician-only", "CLINICIAN_ONLY", "Only a clinician can sign off an image.", Map.of("code", "CLINICIAN_ONLY"));
        }
        if (!"ultrasound".equals(m.kind())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "not-reviewable", "NOT_REVIEWABLE", "Only an ultrasound can be signed off here.", Map.of("code", "NOT_REVIEWABLE"));
        }
        Instant now = clock.now();
        if (m.reviewedAt() != null || !media.markReviewed(tenantId, mediaId, scope.staffId(), now, finding.strip())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-reviewed", "ALREADY_REVIEWED", "This image is already signed off.", Map.of("code", "ALREADY_REVIEWED"));
        }
        audit.record(tenantId, "staff", actor.id(), actor.name(), actor.role(), ip, "visit_media.reviewed", "visit_media", mediaId, null,
                Map.of("reviewed", true, "kind", "ultrasound", "findingChars", finding.strip().length()));
        return new Reviewed(scope.staffId(), now);
    }

    private EpisodeView view(UUID tenantId, GynRepository.Episode e, List<GynRepository.Item> items, LocalDate today) {
        boolean active = "active".equals(e.status());
        int ga = PregnancyMath.gaDays(e.workingEdd(), today);
        String version = PregnancyMath.scheduleVersion(clock.region(tenantId));
        return new EpisodeView(e.id(), e.status(), e.lmp(), e.cycleDays(), e.eddLmp(), e.eddScan(), e.workingEdd(), e.eddSource(),
                active ? ga : null, active ? Math.floorDiv(ga, 7) : null, active ? Math.floorMod(ga, 7) : null, e.gravida(), e.para(), e.riskFlags(), e.outcome(), e.outcomeOn(),
                items.stream().map(i -> new AncItem(i.id(), i.code(), i.dueFrom(), i.dueTo(), i.status(), i.completedOn())).toList(), items.isEmpty() ? null : version);
    }

    private void requireEntitled() {
        if (!specialties.entitled(MODULE)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED", "module", MODULE));
        }
    }

    private static ApiException activeExists() {
        return new ApiException(HttpStatus.CONFLICT, "active-episode-exists", "ACTIVE_EPISODE_EXISTS", "This patient already has an active pregnancy episode.",
                Map.of("code", "ACTIVE_EPISODE_EXISTS"));
    }

    private static ApiException invalid(String code, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code.toLowerCase().replace('_', '-'), code, message, Map.of("code", code));
    }

    private static List<String> flags(List<String> raw) {
        if (raw == null) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) if (s != null && !s.isBlank()) out.add(s.strip());
        return List.copyOf(out);
    }

    private void record(UUID tenantId, ActorDirectory.Actor actor, String ip, String action, UUID id, Map<String, Object> after) {
        audit.record(tenantId, "staff", actor.id(), actor.name(), actor.role(), ip, action, "pregnancy_episodes", id, null, after);
    }
}
