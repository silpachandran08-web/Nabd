package com.nabd.hms.queue;

import com.nabd.hms.queue.ServiceTimeModel.Dist;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-020: the pure chaining of per-station ETAs. */
class Acc020JourneyEtaTest {

    private static final Instant T0 = Instant.parse("2026-12-05T08:00:00Z");
    private static final Dist LAB = Dist.fromMedianP80(300, 420); // 5 min median

    @Test
    void theNextStationIsReachedWhenThePreviousIsLeft() {
        var free = JourneyEta.freeAfter(T0.plusSeconds(600), T0.plusSeconds(900), LAB);
        long mean = Math.round(LAB.meanS());
        assertThat(free.p50()).isEqualTo(T0.plusSeconds(600 + mean));
        assertThat(free.p80()).isEqualTo(T0.plusSeconds(900 + mean));
    }

    @Test
    void anEmptyConsultQueueStillWaitsForThePatientToArrive() {
        // the engine given arrival at T0+10 min on an idle doctor: start = arrival, never before it
        var d = Dist.fromMedianP80(900, 1200);
        var r = EtaEngine.compute(T0, T0, null, 0, java.util.List.of(new EtaEngine.Item(null, null, d, T0.plusSeconds(600)))).getLast();
        assertThat(r.p50At()).isEqualTo(T0.plusSeconds(600));
        assertThat(r.p80At()).isAfterOrEqualTo(r.p50At().plusSeconds(EtaEngine.STEP_S));
    }

    @Test
    void p80NeverEndsBeforeThePreviousStationCouldHaveBeenLeftAtP80() {
        var engine = new EtaEngine.Result(null, null, 1, T0.plusSeconds(1200), T0.plusSeconds(1500));
        var prev = new JourneyEta.Free(T0.plusSeconds(1100), T0.plusSeconds(2000)); // slower than the engine thinks
        assertThat(JourneyEta.atLeast(engine, prev).p80At()).isEqualTo(Instant.parse("2026-12-05T08:35:00Z")); // 2000 s rounded up to 5 min
        assertThat(JourneyEta.atLeast(engine, new JourneyEta.Free(T0, T0.plusSeconds(600))).p80At()).isEqualTo(T0.plusSeconds(1500));
    }

    @Test
    void aRunningConsultFreesTheStationLaterThanNow() {
        var free = JourneyEta.freeWhileRunning(T0, 120, LAB);
        assertThat(free.p50()).isAfter(T0);
        assertThat(free.p80()).isAfterOrEqualTo(free.p50());
    }

    @Test
    void wholeVisitEndsAfterTheLastStationsServiceTime() {
        var end = JourneyEta.visitEnd(T0.plusSeconds(1800), T0.plusSeconds(2100), LAB);
        assertThat(end.p50()).isEqualTo(T0.plusSeconds(1800 + 300));
        assertThat(end.p80()).isEqualTo(T0.plusSeconds(2100 + Math.round(LAB.p80S())));
    }
}
