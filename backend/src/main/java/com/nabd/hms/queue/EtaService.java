package com.nabd.hms.queue;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.queue.EtaEngine.Item;
import com.nabd.hms.queue.EtaEngine.Result;
import com.nabd.hms.queue.EtaEngine.Running;
import com.nabd.hms.queue.EtaRepository.Entry;
import com.nabd.hms.queue.ServiceTimeModel.Dist;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * ACC-017: loads one doctor-day, runs EtaEngine and keeps the Valkey projection current. Call order is the CallOrderPolicy
 * of ACC-012; booked-not-arrived patients follow the checked-in ones and cannot be called before their slot.
 */
@Service
public class EtaService {

    private static final Set<String> RUNNING = Set.of("in_consult");

    /**
     * ACC-012: checked_in / waiting entries follow the CallOrderPolicy (priority, booked, walk-in interleave, reserved slots). Entries
     * in another pre-stage (vitals, billing) and the running consult keep their place ahead of them, in check-in order.
     */
    @Transactional(propagation = Propagation.MANDATORY) // marker: always called inside the caller's tx
    private List<Entry> inCallOrder(List<Entry> entries, UUID tid, UUID doctorId, LocalDate day, Instant now, ZoneId zone) {
        var placed = callOrder.order(tid, doctorId, day, now, zone);
        java.util.Map<UUID, Integer> rank = new java.util.HashMap<>();
        for (int i = 0; i < placed.size(); i++) rank.put(placed.get(i).id(), i);
        List<Entry> out = new ArrayList<>(entries.stream().filter(e -> !rank.containsKey(e.id())).toList());
        out.addAll(entries.stream().filter(e -> rank.containsKey(e.id())).sorted(java.util.Comparator.comparingInt(e -> rank.get(e.id()))).toList());
        return out;
    }

    /** Live compute plus the newcomer figure (a patient checking in right now), both from the same pass. */
    record Computed(List<Result> results, Instant newcomerP50) {
    }

    private final EtaRepository repo;
    private final ServiceTimeService serviceTimes;
    private final EtaProjection projection;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final CallOrderResolver callOrder;
    private final EtaAccuracyRepository accuracy;
    private final EtaPredictionLog predictions;

    EtaService(EtaRepository repo, ServiceTimeService serviceTimes, EtaProjection projection, TenantContext tenantContext, ClinicClock clock,
               CallOrderResolver callOrder,
               EtaAccuracyRepository accuracy, EtaPredictionLog predictions) {
        this.accuracy = accuracy;
        this.predictions = predictions;
        this.callOrder = callOrder;
        this.repo = repo;
        this.serviceTimes = serviceTimes;
        this.projection = projection;
        this.tenantContext = tenantContext;
        this.clock = clock;
    }

    /** The state of one doctor-day that the engine runs on. */
    private record Load(Running running, List<Item> ahead, int delay) {
    }

    @Transactional
    private Load load(UUID tid, UUID doctorId, LocalDate day, Instant now) {
        ZoneId zone = clock.zone(tid);
        List<Entry> entries = inCallOrder(repo.entries(tid, doctorId, day), tid, doctorId, day, now, zone);
        Running running = null;
        List<Item> ahead = new ArrayList<>();
        // one estimate (3 queries) per distinct visit type, not per queued entry: it was an N+1 under the check-in doctor-day lock (ACC-003)
        var dists = new java.util.HashMap<List<String>, Dist>();
        java.util.function.BiFunction<String, String, Dist> est = (vt, sp) ->
                dists.computeIfAbsent(java.util.Arrays.asList(vt, sp), k -> serviceTimes.estimate(doctorId, vt, sp).dist());
        for (Entry e : entries) {
            Dist d = est.apply(e.visitType(), e.specialty());
            if (RUNNING.contains(e.status())) {
                running = new Running(Math.max(0, Duration.between(e.startedAt() == null ? now : e.startedAt(), now).toSeconds()), d);
            } else {
                ahead.add(new Item(e.id(), e.appointmentId(), d, null));
            }
        }
        // ACC-024: a booked patient's slot moves by the time the doctor spent paused (waiting patients are computed from now)
        long pausedSeconds = repo.pausedMinutes(tid, doctorId, day, now) * 60L;
        for (var b : repo.bookedNotArrived(tid, doctorId, clock.dayStart(tid, day), clock.dayStart(tid, day.plusDays(1)))) {
            ahead.add(new Item(null, b.appointmentId(), est.apply(b.followUp() ? "follow_up" : "new", "default"),
                    b.startTime().plusSeconds(pausedSeconds)));
        }
        return new Load(running, ahead, repo.activeDelayMinutes(tid, doctorId, day, now));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Computed compute(UUID doctorId, LocalDate day) {
        UUID tid = tenantContext.current();
        Instant now = clock.now();
        Load l = load(tid, doctorId, day, now);
        List<Result> out = EtaEngine.compute(now, now, l.running(), l.delay(), l.ahead());
        // the newcomer joins behind everyone already waiting
        List<Item> withNewcomer = new ArrayList<>(l.ahead());
        withNewcomer.add(new Item(null, null, serviceTimes.estimate(doctorId, "new", "default").dist(), null));
        Result last = EtaEngine.compute(now, now, l.running(), l.delay(), withNewcomer).getLast();
        return new Computed(out, last.p50At());
    }

    /** ACC-020: a patient who reaches this doctor's queue at {@code arriveAt} (the end of their previous station), behind whoever waits now; {@code own} is their service time here. */
    @Transactional(propagation = Propagation.MANDATORY)
    Result arrivingAt(UUID doctorId, LocalDate day, Instant arriveAt, Dist own) {
        Instant now = clock.now();
        Load l = load(tenantContext.current(), doctorId, day, now);
        List<Item> withVisitor = new ArrayList<>(l.ahead());
        withVisitor.add(new Item(null, null, own, arriveAt));
        return EtaEngine.compute(now, now, l.running(), l.delay(), withVisitor).getLast();
    }

    /** Recompute and publish. Idempotent: running it twice in a row changes nothing visible (v still advances). */
    @Transactional(propagation = Propagation.MANDATORY)
    public long recompute(UUID doctorId, LocalDate day) {
        Computed c = compute(doctorId, day);
        long v = projection.write(tenantContext.current(), doctorId, day, c.results(), c.newcomerP50());
        logFirstPredictions(doctorId, day, c.results());
        return v;
    }

    /** ACC-019: the first range shown for a checked-in patient is the promise the accuracy rollup measures. Off the request path (runs in the debounced recompute). */
    @Transactional(propagation = Propagation.MANDATORY) // marker: always called inside the caller's tx
    private void logFirstPredictions(UUID doctorId, LocalDate day, List<Result> results) {
        accuracy.lockDay(tenantContext.current(), doctorId, day);
        var logged = accuracy.loggedEntries(tenantContext.current(), doctorId, day);
        for (Result r : results) {
            if (r.entryId() != null && !logged.contains(r.entryId())) {
                predictions.record(r.entryId(), r.appointmentId(), doctorId, r.p50At(), r.p80At());
            }
        }
    }

    /** The projection if present, else a live compute that also fills it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Day day(UUID doctorId, LocalDate day) {
        UUID tid = tenantContext.current();
        var snap = projection.read(tid, doctorId, day);
        if (snap.isPresent()) {
            List<Result> rs = new ArrayList<>();
            snap.get().byKey().forEach((k, f) -> {
                UUID id = UUID.fromString(k.substring(2));
                rs.add(new Result(k.startsWith("e:") ? id : null, k.startsWith("a:") ? id : null, (int) f[0], Instant.ofEpochSecond(f[1]), Instant.ofEpochSecond(f[2])));
            });
            rs.sort(java.util.Comparator.comparingInt(Result::position));
            return new Day(snap.get().v(), rs, snap.get().newcomerP50() == null ? null : Instant.ofEpochSecond(snap.get().newcomerP50()));
        }
        Computed c = compute(doctorId, day);
        long v = projection.write(tid, doctorId, day, c.results(), c.newcomerP50());
        return new Day(Math.max(v, 0), c.results(), c.newcomerP50());
    }

    record Day(long v, List<Result> results, Instant newcomerP50) {
    }

    /** "10:40-10:55" in the clinic's zone. */
    String label(Result r) {
        var f = java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(clock.zone(tenantContext.current()));
        return f.format(r.p50At()) + "-" + f.format(r.p80At());
    }
}
