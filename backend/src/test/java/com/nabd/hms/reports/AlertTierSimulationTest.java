package com.nabd.hms.reports;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-034: simulation correctness on fixture counts. */
class AlertTierSimulationTest {

    private static final List<AlertAnalyticsRepository.Base> BASE = List.of(
            new AlertAnalyticsRepository.Base("ddi", "major", "interruptive", 200, 100, 10),
            new AlertAnalyticsRepository.Base("ddi", "moderate", "interruptive", 300, 290, 5),
            new AlertAnalyticsRepository.Base("ddi", "minor", "advisory", 500, 0, 0));

    @Test
    void currentFigures() {
        AlertTierSimulation.Result r = AlertTierSimulation.project(BASE, Map.of(), 100);
        assertThat(r.interruptivePer20Rx()).isEqualTo(100.0); // 500 interruptive over 100 Rx
        assertThat(r.overrideRate()).isEqualTo(0.78); // 390 of the 500 that ask for a decision
    }

    @Test
    void relaxingTheNoisyRuleDropsBothFigures() {
        AlertTierSimulation.Result r = AlertTierSimulation.project(BASE, Map.of("ddi:moderate", "advisory"), 100);
        assertThat(r.interruptivePer20Rx()).isEqualTo(40.0);
        assertThat(r.overrideRate()).isEqualTo(0.5);
    }

    @Test
    void tighteningAddsToTheLoadAndNoRxIsZeroNotNaN() {
        assertThat(AlertTierSimulation.project(BASE, Map.of("ddi:minor", "interruptive"), 100).interruptivePer20Rx()).isEqualTo(200.0);
        assertThat(AlertTierSimulation.project(BASE, Map.of(), 0).interruptivePer20Rx()).isZero();
        assertThat(AlertTierSimulation.project(List.of(), Map.of(), 10).overrideRate()).isZero();
    }
}
