package com.nabd.hms.platform.incident;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-051: the regulator clocks and their 75% red threshold, on a fixed clock. */
class IncidentClocksTest {

    private static final Instant T = Instant.parse("2026-12-10T10:00:00Z");

    @Test
    void indiaGetsSixHourAndSeventyTwoHourClocksFromDetectionOtherMarketsNone() {
        var in = IncidentClocks.forRegion("IN", T);
        assertThat(in.get("cert_in")).isEqualTo(T.plusSeconds(6 * 3600));
        assertThat(in.get("dpdp_board")).isEqualTo(T.plusSeconds(72 * 3600));
        assertThat(IncidentClocks.forRegion("SA", T)).isEmpty();
        assertThat(IncidentClocks.forRegion("AE", T)).isEmpty();
    }

    @Test
    void clockTurnsRedAtSeventyFivePercentThenOverdueAndMetStopsIt() {
        Instant due = T.plusSeconds(6 * 3600);
        assertThat(IncidentClocks.state(T, due, T.plusSeconds(4 * 3600 + 29 * 60), null)).isEqualTo("running");
        assertThat(IncidentClocks.state(T, due, T.plusSeconds(4 * 3600 + 30 * 60), null)).isEqualTo("red");
        assertThat(IncidentClocks.state(T, due, due.minusSeconds(1), null)).isEqualTo("red");
        assertThat(IncidentClocks.state(T, due, due, null)).isEqualTo("overdue");
        assertThat(IncidentClocks.state(T, due, due.plusSeconds(9999), T.plusSeconds(3600))).isEqualTo("met");
        assertThat(IncidentClocks.state(T, due, due.plusSeconds(9999), due.plusSeconds(60))).isEqualTo("met_late");
        // the 72 h clock: red from 54 h
        Instant d72 = T.plusSeconds(72 * 3600);
        assertThat(IncidentClocks.state(T, d72, T.plusSeconds(53 * 3600), null)).isEqualTo("running");
        assertThat(IncidentClocks.state(T, d72, T.plusSeconds(54 * 3600), null)).isEqualTo("red");
    }
}
