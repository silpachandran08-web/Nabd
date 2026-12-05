package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.queue.EtaEngine.Result;
import com.nabd.hms.queue.JourneyRepository.Leg;
import com.nabd.hms.queue.JourneyRepository.Template;
import com.nabd.hms.queue.ServiceTimeModel.Dist;
import com.nabd.hms.queue.dto.JourneyDtos.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ACC-020: multi-station visits. A template lists the stations; completing one closes its leg and opens the next in 'waiting' (QueueService's
 * transfer machinery, with its CAS), and the view gives every station a range from EtaEngine, chained: the next station is reached when the
 * previous one is left.
 */
@Service
class JourneyService {

    private static final Set<String> DONE = Set.of("transferred_out", "completed");

    private final JourneyRepository repo;
    private final QueueService queue;
    private final EtaService eta;
    private final EtaRepository etaRepo;
    private final ServiceTimeService serviceTimes;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    JourneyService(JourneyRepository repo, QueueService queue, EtaService eta, EtaRepository etaRepo, ServiceTimeService serviceTimes,
                   ClinicClock clock, AuditService audit, EventPublisher events, ActorDirectory actors) {
        this.repo = repo;
        this.queue = queue;
        this.eta = eta;
        this.etaRepo = etaRepo;
        this.serviceTimes = serviceTimes;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    private static ApiException bad(String code, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "Journey", detail);
    }

    @Transactional
    TemplateCreated create(UUID tenantId, UUID staffId, TemplateWrite req) {
        for (StationWrite s : req.stations()) {
            if ((s.medianSeconds() == null) != (s.p80Seconds() == null)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "stations: give both medianSeconds and p80Seconds, or neither");
            }
            if (s.medianSeconds() != null && s.p80Seconds() < s.medianSeconds()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "stations: p80Seconds must not be below medianSeconds");
            }
            if (!repo.departmentExists(tenantId, s.departmentId())) {
                throw new ApiException(HttpStatus.NOT_FOUND, "department-not-found", "Department not found", "A station's department doesn't exist in this clinic.");
            }
        }
        repo.lockCode(tenantId, req.code());
        int version = repo.nextVersion(tenantId, req.code());
        UUID id = repo.insert(tenantId, req.code(), req.name().strip(), version, req.stations(), staffId);
        var actor = actors.findActor(tenantId, staffId).orElseThrow();
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "journey_template.create", "journey_template", id, null,
                Map.of("code", req.code(), "version", version, "stations", req.stations().size()));
        return new TemplateCreated(id, version);
    }

    @Transactional
    List<TemplateResponse> list(UUID tenantId) {
        return repo.latest(tenantId).stream().map(t -> new TemplateResponse(t.id(), t.code(), t.name(), t.version(), t.stations())).toList();
    }

    /** Starts a journey on a checked-in entry: it becomes station 1, so the template's first station must be the entry's own department. */
    @Transactional
    JourneyView attach(UUID tenantId, UUID staffId, UUID entryId, UUID templateId) {
        var row = queue.entryRow(tenantId, entryId);
        Template t = repo.template(tenantId, templateId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "journey-template-not-found", "Template not found", "That journey template doesn't exist."));
        if (DONE.contains(row.status()) || "no_show".equals(row.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "visit-closed", "Visit closed", "This visit has already left the queue.");
        }
        if (!t.stations().getFirst().departmentId().equals(row.departmentId())) {
            throw bad("journey-station-mismatch", "This visit is not at the first station of that journey.");
        }
        if (repo.attach(tenantId, entryId, templateId) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "already-in-journey", "Already in a journey", "This visit already follows a journey.");
        }
        var actor = actors.findActor(tenantId, staffId).orElseThrow();
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "queue.journey_start", "queue_entry", entryId, null,
                Map.of("templateId", templateId, "version", t.version()));
        return view(tenantId, row.encounterId());
    }

    @Transactional
    CompleteResponse completeStation(UUID tenantId, UUID staffId, UUID entryId, String expectedStatus) {
        var pos = repo.position(tenantId, entryId).orElseThrow(ApiException::notFound);
        if (pos.templateId() == null) {
            throw bad("not-in-journey", "This visit does not follow a journey.");
        }
        Template t = repo.template(tenantId, pos.templateId()).orElseThrow(ApiException::notFound);
        int seq = pos.seq();
        if (seq >= t.stations().size()) {
            throw bad("journey-final-station", "This is the last station: finish the visit through billing.");
        }
        var next = t.stations().get(seq); // index seq = station seq + 1
        LocalDate today = clock.clinicDate(tenantId);
        List<UUID> onDuty = queue.onDutyDoctors(tenantId, next.departmentId(), today);
        if (onDuty.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "no-doctor-on-duty", "No one on duty at the next station",
                    "Nobody is on duty at the next station today.", Map.of("code", "NO_DOCTOR_ON_DUTY"));
        }
        var closed = queue.closeLegForStation(tenantId, staffId, entryId, expectedStatus);
        UUID nextId = queue.openStationLeg(tenantId, staffId, closed, next.departmentId(), onDuty.getFirst());
        repo.setPosition(tenantId, nextId, t.id(), seq + 1);
        var data = new LinkedHashMap<String, Object>();
        data.put("encounterId", closed.encounterId());
        data.put("stationSeq", seq);
        data.put("nextQueueEntryId", nextId);
        events.publish(tenantId, DomainEventType.VISIT_STATION_COMPLETED, closed.encounterId(), data);
        var actor = actors.findActor(tenantId, staffId).orElseThrow();
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "queue.station_complete", "queue_entry", entryId,
                Map.of("stationSeq", seq), Map.of("nextEntryId", nextId, "stationSeq", seq + 1));
        return new CompleteResponse(queue.entryResponse(tenantId, entryId), queue.entryResponse(tenantId, nextId));
    }

    private Dist distOf(StationWrite s, UUID doctorId) {
        return s.medianSeconds() != null ? Dist.fromMedianP80(s.medianSeconds(), s.p80Seconds()) : serviceTimes.estimate(doctorId, "new", "default").dist();
    }

    /** All stations of one visit in order with status and range; the whole-visit estimate follows the last. Empty for a visit with no journey. */
    @Transactional
    JourneyView view(UUID tenantId, UUID encounterId) {
        List<Leg> legs = repo.legs(tenantId, encounterId);
        if (legs.isEmpty()) {
            return new JourneyView(List.of(), null, null);
        }
        Template t = repo.template(tenantId, legs.getFirst().templateId()).orElseThrow(ApiException::notFound);
        Map<Integer, Leg> bySeq = new HashMap<>();
        legs.forEach(l -> bySeq.put(l.seq(), l)); // legs are ordered, the newest of a seq wins
        Instant now = clock.now();
        LocalDate today = clock.clinicDate(tenantId);
        List<StationView> out = new ArrayList<>();
        JourneyEta.Free free = null; // when the patient leaves the previous station; null = not known
        boolean unknown = false;
        Instant lastStart50 = null, lastStart80 = null;
        Dist lastDist = null;
        for (int i = 1; i <= t.stations().size(); i++) {
            StationWrite s = t.stations().get(i - 1);
            String name = s.name() == null || s.name().isBlank() ? s.kind() : s.name();
            Leg leg = bySeq.get(i);
            if (leg != null && DONE.contains(leg.status())) {
                out.add(new StationView(i, name, s.kind(), s.optional(), "done", null, null));
                continue;
            }
            Result r = null;
            UUID doctor = leg == null ? null : leg.doctorId();
            Dist d = null;
            if (!unknown) {
                if (leg == null) { // not reached: behind whoever waits now at the least loaded doctor of that department
                    doctor = queue.onDutyDoctors(tenantId, s.departmentId(), today).stream().findFirst().orElse(null);
                    if (doctor != null && free != null) {
                        d = distOf(s, doctor);
                        r = JourneyEta.atLeast(eta.arrivingAt(doctor, today, free.p50(), d), free);
                    }
                } else {
                    d = distOf(s, doctor);
                    final UUID entry = leg.id();
                    if ("in_consult".equals(leg.status())) {
                        Instant started = etaRepo.entries(tenantId, doctor, leg.queueDate()).stream().filter(e -> e.id().equals(entry))
                                .map(EtaRepository.Entry::startedAt).filter(java.util.Objects::nonNull).findFirst().orElse(now);
                        free = JourneyEta.freeWhileRunning(now, Math.max(0, Duration.between(started, now).toSeconds()), d);
                    } else {
                        r = eta.day(doctor, leg.queueDate()).results().stream().filter(x -> entry.equals(x.entryId())).findFirst().orElse(null);
                    }
                }
                if (r == null && !(leg != null && "in_consult".equals(leg.status()))) {
                    unknown = true; // no figure for this station: later ones cannot be chained honestly
                } else if (r != null) {
                    free = JourneyEta.freeAfter(r.p50At(), r.p80At(), d);
                    lastStart50 = r.p50At();
                    lastStart80 = r.p80At();
                    lastDist = d;
                } else {
                    lastStart50 = null;
                }
            }
            out.add(new StationView(i, name, s.kind(), s.optional(), leg == null ? "pending" : leg.status(),
                    r == null ? null : r.p50At(), r == null ? null : r.p80At()));
        }
        Instant end50 = null, end80 = null;
        if (!unknown && lastStart50 != null && lastDist != null) {
            var end = JourneyEta.visitEnd(lastStart50, lastStart80, lastDist);
            end50 = end.p50();
            end80 = end.p80();
        }
        return new JourneyView(out, end50, end80);
    }

    @Transactional
    JourneyView viewOfEntry(UUID tenantId, UUID entryId) {
        return view(tenantId, repo.encounterOf(tenantId, entryId).orElseThrow(ApiException::notFound));
    }
}
