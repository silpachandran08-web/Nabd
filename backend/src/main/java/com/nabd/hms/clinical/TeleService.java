package com.nabd.hms.clinical;

import com.nabd.hms.clinical.TeleDtos.ChecksRequest;
import com.nabd.hms.clinical.TeleDtos.ChecksResponse;
import com.nabd.hms.clinical.TeleDtos.LinkResponse;
import com.nabd.hms.clinical.TeleDtos.PublicDoctor;
import com.nabd.hms.clinical.TeleDtos.PublicSession;
import com.nabd.hms.clinical.TeleDtos.RoomResponse;
import com.nabd.hms.clinical.TeleDtos.SessionView;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.PractitionerRecords;
import com.nabd.hms.queue.api.VisitQueries;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-059: the pre-call gate and the partner room of a teleconsult. The doctor records identity (with an ID type for a first consult),
 * consent (implied only for a booking the patient made and paid, explicit otherwise) and recording consent; only then is a room made and
 * a 10-minute doctor link issued. The patient opens a secure link (random; only its hash is stored) that shows the doctor's name and
 * registration number, asks for a device check, and gives a 10-minute join link from 10 minutes before the start. Recording is asked of
 * the partner only with the patient's consent. Names, links and tokens are never logged or put in events.
 */
@Service
class TeleService {

    static final Duration JOIN_TTL = Duration.ofMinutes(10);
    static final Duration OPENS_BEFORE = Duration.ofMinutes(10);
    static final Duration LINK_AFTER_START = Duration.ofHours(2);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TeleRepository repo;
    private final TeleVideoProvider video;
    private final VisitQueries visits;
    private final ClinicalAuthority authority;
    private final ActorDirectory actors;
    private final PractitionerRecords practitioners;
    private final AuditService audit;
    private final EventPublisher events;
    private final ClinicClock clock;

    TeleService(TeleRepository repo, TeleVideoProvider video, VisitQueries visits, ClinicalAuthority authority, ActorDirectory actors,
                PractitionerRecords practitioners, AuditService audit, EventPublisher events, ClinicClock clock) {
        this.repo = repo;
        this.video = video;
        this.visits = visits;
        this.authority = authority;
        this.actors = actors;
        this.practitioners = practitioners;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
    }

    // ── doctor side ───────────────────────────────────────────────────────

    @Transactional
    public ChecksResponse checks(UUID tenantId, UUID entryId, UUID staffId, boolean canApprove, ChecksRequest req, String ip) {
        VisitQueries.Visit v = visit(tenantId, entryId);
        authority.require(tenantId, v.doctorId(), staffId, canApprove, "run a teleconsult for");
        TeleRepository.Session s = ensure(tenantId, entryId, v);
        boolean implied = "implied_patient_initiated".equals(req.consent());
        if (implied && s.bookingRef() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CONSENT_EXPLICIT_REQUIRED", "Explicit consent needed",
                    "Only a video visit the patient booked and paid for counts as implied consent. Record explicit consent.");
        }
        String idType = req.identityVerified().idType() == null || req.identityVerified().idType().isBlank() ? null : req.identityVerified().idType().strip();
        if (s.firstConsult() && idType == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ID_TYPE_REQUIRED", "ID type needed", "A first consult needs the type of ID the patient showed.");
        }
        if (repo.recordChecks(tenantId, entryId, req.identityVerified().method(), idType, req.consent(), req.recordingConsent(), req.modality(), staffId, clock.now(), s.firstConsult()) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "CALL_STARTED", "Call already started", "The checks cannot change once the call has started.");
        }
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("identityMethod", req.identityVerified().method());
        after.put("idType", idType);
        after.put("consent", req.consent());
        after.put("recordingConsent", req.recordingConsent());
        after.put("modality", req.modality());
        after.put("bookingRef", s.bookingRef() == null ? null : s.bookingRef().toString());
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "teleconsult.checks_recorded", "teleconsult_session", s.id(), null, after);
        return new ChecksResponse(true, s.firstConsult(), req.consent());
    }

    /** 409 CHECKS_INCOMPLETE until the checks are recorded. The first call makes the room and marks the call started; later calls give a fresh doctor link. */
    @Transactional
    public RoomResponse room(UUID tenantId, UUID entryId, UUID staffId, boolean canApprove, String ip) {
        VisitQueries.Visit v = visit(tenantId, entryId);
        authority.require(tenantId, v.doctorId(), staffId, canApprove, "start a teleconsult for");
        TeleRepository.Session s = repo.byEntry(tenantId, entryId).filter(TeleRepository.Session::checksComplete)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "CHECKS_INCOMPLETE", "Checks incomplete", "Record identity and consent before starting the call."));
        if (s.endedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "CALL_ENDED", "Call ended", "This teleconsult has ended.");
        }
        Instant now = clock.now();
        TeleVideoProvider.Room room;
        if (s.roomRef() == null) {
            room = video.createRoom(tenantId, s.id(), repo.region(tenantId), s.recordingConsent());
            repo.setRoom(tenantId, entryId, room.partner(), room.ref());
            repo.markStarted(tenantId, entryId, now);
            ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
            audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "teleconsult.started", "teleconsult_session", s.id(), null,
                    Map.of("partner", room.partner(), "modality", s.modality(), "recording", s.recordingConsent()));
        } else {
            room = new TeleVideoProvider.Room(s.partner(), s.roomRef());
        }
        Instant exp = now.plus(JOIN_TTL);
        return new RoomResponse(room.ref(), video.joinUrl(room, "doctor", exp), exp);
    }

    /** Makes (or replaces) the patient's secure link. The token is returned once; the database keeps only its hash. */
    @Transactional
    public LinkResponse link(UUID tenantId, UUID entryId, UUID staffId, boolean canApprove, String ip) {
        VisitQueries.Visit v = visit(tenantId, entryId);
        authority.require(tenantId, v.doctorId(), staffId, canApprove, "share a teleconsult link for");
        TeleRepository.Session s = ensure(tenantId, entryId, v);
        Instant now = clock.now();
        Instant base = s.startsAt() != null && s.startsAt().isAfter(now) ? s.startsAt() : now;
        Instant expires = base.plus(LINK_AFTER_START);
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = tenantId + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        repo.setLink(tenantId, entryId, sha256(token), expires);
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "teleconsult.link_issued", "teleconsult_session", s.id(), null, Map.of("expiresAt", expires.toString()));
        return new LinkResponse("/tele/" + token, expires);
    }

    @Transactional
    public SessionView end(UUID tenantId, UUID entryId, UUID staffId, boolean canApprove, String ip) {
        VisitQueries.Visit v = visit(tenantId, entryId);
        authority.require(tenantId, v.doctorId(), staffId, canApprove, "end a teleconsult for");
        TeleRepository.Session s = repo.byEntry(tenantId, entryId).orElseThrow(ApiException::notFound);
        if (s.startedAt() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "CALL_NOT_STARTED", "Call not started", "This teleconsult has not started.");
        }
        Instant now = clock.now();
        int seconds = (int) Math.max(0, Duration.between(s.startedAt(), now).getSeconds());
        if (repo.end(tenantId, entryId, now, seconds) == 1) { // a second tap changes nothing and sends nothing
            ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
            audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "teleconsult.ended", "teleconsult_session", s.id(), null, Map.of("durationSeconds", seconds, "modality", s.modality()));
            events.publish(tenantId, DomainEventType.TELECONSULT_ENDED, s.id(), Map.of("queueEntryId", entryId, "durationSeconds", seconds, "modality", s.modality()));
        }
        return view(repo.byEntry(tenantId, entryId));
    }

    /** What the visit record shows: the checks and the call's start, end, duration and modality. */
    @Transactional(readOnly = true)
    public SessionView get(UUID tenantId, UUID entryId) {
        return view(repo.byEntry(tenantId, entryId));
    }

    // ── patient side (secure link) ────────────────────────────────────────

    @Transactional
    public PublicSession open(String token, String ip) {
        TeleRepository.Session s = bySecureLink(token);
        UUID tenantId = tenantOf(token);
        Instant now = clock.now();
        Instant opensAt = s.startsAt() == null ? null : s.startsAt().minus(OPENS_BEFORE);
        PublicDoctor doctor = new PublicDoctor(actors.findActor(tenantId, s.doctorId()).map(ActorDirectory.Actor::name).orElse(null),
                practitioners.find(List.of(s.doctorId())).stream().findFirst().map(PractitionerRecords.Practitioner::registrationNo).orElse(null));
        String state;
        String joinUrl = null;
        if (s.endedAt() != null) {
            state = "ended";
        } else if (opensAt != null && now.isBefore(opensAt)) {
            state = "too_early";
        } else if (s.roomRef() == null) {
            state = "waiting_for_doctor";
        } else if (s.deviceCheckAt() == null) {
            state = "device_check";
        } else {
            state = "ready";
            joinUrl = video.joinUrl(new TeleVideoProvider.Room(s.partner(), s.roomRef()), "patient", now.plus(JOIN_TTL));
            audit.record(tenantId, "system", null, "Teleconsult link", "Patient", ip, "teleconsult.patient_join_issued", "teleconsult_session", s.id(), null, Map.of("modality", s.modality()));
        }
        return new PublicSession(doctor, s.startsAt(), opensAt, state, s.modality(), joinUrl);
    }

    @Transactional
    public void deviceChecked(String token, String ip) {
        TeleRepository.Session s = bySecureLink(token);
        repo.markDeviceChecked(s.id(), clock.now());
        audit.record(tenantOf(token), "system", null, "Teleconsult link", "Patient", ip, "teleconsult.device_checked", "teleconsult_session", s.id(), null, Map.of());
    }

    /** The clinic named in a link (its prefix); the hash lookup still has to match, so a forged prefix finds nothing. */
    static UUID tenantOf(String token) {
        try {
            return UUID.fromString(token.substring(0, token.indexOf('.')));
        } catch (RuntimeException e) {
            throw unknownLink();
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private TeleRepository.Session bySecureLink(String token) {
        TeleRepository.Session s = repo.byLink(sha256(token)).orElseThrow(TeleService::unknownLink);
        if (s.linkExpiresAt() == null || !s.linkExpiresAt().isAfter(clock.now())) {
            throw new ApiException(HttpStatus.GONE, "LINK_EXPIRED", "Link expired", "This link has expired. Ask the clinic for a new one.");
        }
        return s;
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private VisitQueries.Visit visit(UUID tenantId, UUID entryId) {
        return visits.visit(tenantId, entryId).orElseThrow(ApiException::notFound);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private TeleRepository.Session ensure(UUID tenantId, UUID entryId, VisitQueries.Visit v) {
        VisitQueries.Teleconsult booked = visits.teleconsult(tenantId, entryId).orElse(null);
        boolean first = visits.completedInPersonVisits(tenantId, v.patientId(), v.doctorId()).isEmpty();
        repo.ensure(tenantId, v.patientId(), entryId, v.doctorId(), booked == null ? null : booked.appointmentId(), booked == null ? null : booked.startsAt(), first);
        return repo.byEntry(tenantId, entryId).orElseThrow(ApiException::notFound);
    }

    private static SessionView view(java.util.Optional<TeleRepository.Session> found) {
        if (found.isEmpty()) {
            return new SessionView(false, false, false, null, null, null, false, null, null, null, null, null);
        }
        TeleRepository.Session s = found.get();
        return new SessionView(true, s.firstConsult(), s.checksComplete(), s.identityMethod(), s.idType(), s.consentKind(), s.recordingConsent(), s.modality(),
                s.startedAt(), s.endedAt(), s.durationSeconds(), s.deviceCheckAt());
    }

    private static ApiException unknownLink() {
        return new ApiException(HttpStatus.NOT_FOUND, "UNKNOWN_LINK", "Unknown link", "This link is not valid.");
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
