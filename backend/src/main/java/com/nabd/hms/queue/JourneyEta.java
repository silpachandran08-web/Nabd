package com.nabd.hms.queue;

import com.nabd.hms.queue.ServiceTimeModel.Dist;

import java.time.Instant;

/** ACC-020: the pure chaining of per-station ETAs. A station's ETA comes from EtaEngine; this carries one station's finish into the next one's arrival. */
final class JourneyEta {

    private JourneyEta() {
    }

    /** When the patient frees the station: the engine's start range plus the station's mean service time. */
    record Free(Instant p50, Instant p80) {
    }

    static Free freeAfter(Instant start50, Instant start80, Dist d) {
        long mean = Math.round(d.meanS());
        return new Free(start50.plusSeconds(mean), start80.plusSeconds(mean));
    }

    /** A consult already running: p50 from the remaining-time model, p80 a further (p80 - median) of service later. */
    static Free freeWhileRunning(Instant now, double elapsedS, Dist d) {
        Instant p50 = now.plusSeconds(Math.round(ServiceTimeModel.remaining(d, elapsedS)));
        return new Free(p50, p50.plusSeconds(Math.max(0, Math.round(d.p80S() - d.medianS()))));
    }

    /** The next station's range: the engine's, but never ending before the previous station could have been left at p80. */
    static EtaEngine.Result atLeast(EtaEngine.Result r, Free prev) {
        long floor = -Math.floorDiv(-prev.p80().getEpochSecond(), EtaEngine.STEP_S) * EtaEngine.STEP_S;
        return r.p80At().getEpochSecond() >= floor ? r
                : new EtaEngine.Result(r.entryId(), r.appointmentId(), r.position(), r.p50At(), Instant.ofEpochSecond(floor));
    }

    /** The whole visit: the last station's start range plus its median and p80 service. Conservative on p80 (sum of the two p80s). */
    static Free visitEnd(Instant start50, Instant start80, Dist last) {
        return new Free(start50.plusSeconds(Math.round(last.medianS())), start80.plusSeconds(Math.round(last.p80S())));
    }
}
