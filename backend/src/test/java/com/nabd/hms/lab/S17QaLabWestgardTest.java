package com.nabd.hms.lab;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-A (PHL-054): hand-built z-score sequences against the Westgard multirule, with the exact boundaries. */
class S17QaLabWestgardTest {

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    private static List<BigDecimal> zs(String... s) {
        return Stream.of(s).map(BigDecimal::new).toList();
    }

    private static LabWestgard.Evaluation run(List<BigDecimal> history, String... z) {
        return LabWestgard.evaluate(history, zs(z));
    }

    @Test
    void oneThreeSigmaBoundary() {
        assertThat(run(List.of(), "3.0").status()).as("exactly 3 SD is inside 1-3s").isEqualTo("warn");
        assertThat(run(List.of(), "3.01").rules()).containsExactly("1-3s");
        assertThat(run(List.of(), "-3.01").status()).isEqualTo("reject");
        assertThat(run(List.of(), "-3.0").status()).isEqualTo("warn");
    }

    @Test
    void oneTwoSigmaIsAWarningOnlyAndExactlyTwoIsInside() {
        assertThat(run(List.of(), "2.0").status()).isEqualTo("accept");
        assertThat(run(List.of(), "-2.0").status()).isEqualTo("accept");
        LabWestgard.Evaluation w = run(List.of(), "2.01");
        assertThat(w.status()).isEqualTo("warn");
        assertThat(w.rules()).containsExactly("1-2s");
        assertThat(run(List.of(), "-2.5").status()).isEqualTo("warn");
    }

    @Test
    void twoTwoSigmaAcrossRunsAndAcrossLevelsButNotAcrossSides() {
        assertThat(run(zs("2.5"), "2.5").rules()).containsExactly("2-2s");
        assertThat(run(List.of(), "2.5", "2.6").rules()).as("two levels of one run").contains("2-2s");
        assertThat(run(zs("-2.5"), "-2.5").rules()).contains("2-2s");
        assertThat(run(zs("2.5"), "-2.5").rules()).as("opposite sides across runs is not 2-2s").doesNotContain("2-2s");
        assertThat(run(zs("2.0"), "2.5").rules()).as("exactly 2.0 is not beyond 2 SD").doesNotContain("2-2s");
        assertThat(run(zs("2.5", "0.1"), "2.5").status()).as("a point between breaks the pair").isEqualTo("warn");
    }

    @Test
    void rangeFourSigma() {
        assertThat(run(List.of(), "2.1", "-2.1").rules()).contains("R-4s");
        assertThat(run(List.of(), "-2.1", "2.1").rules()).contains("R-4s");
        assertThat(run(List.of(), "2.0", "-2.0").status()).as("exactly 2 SD both sides").isEqualTo("accept");
        assertThat(run(zs("2.5"), "-2.5").rules()).as("different runs are not a range").doesNotContain("R-4s");
    }

    @Test
    void fourOneSigmaIsStrictAndNeedsFourOnTheSameSide() {
        assertThat(run(zs("1.1", "1.2", "1.3"), "1.4").rules()).containsExactly("4-1s");
        assertThat(run(zs("1.1", "1.2", "1.3"), "1.0").status()).as("exactly 1 SD breaks the streak").isEqualTo("accept");
        assertThat(run(zs("1.1", "1.2", "-1.3"), "1.4").status()).isEqualTo("accept");
        assertThat(run(zs("1.1", "1.2"), "1.3").status()).as("three is not enough").isEqualTo("accept");
        assertThat(run(zs("-1.1", "-1.2", "-1.3"), "-1.4").rules()).containsExactly("4-1s");
    }

    @Test
    void tenXOnTheSameSideOfTheMean() {
        List<BigDecimal> nine = zs("0.1", "0.2", "0.3", "0.1", "0.2", "0.3", "0.1", "0.2", "0.3");
        assertThat(run(nine, "0.1").rules()).containsExactly("10x");
        assertThat(run(nine, "0.0").status()).as("a value on the mean breaks it").isEqualTo("accept");
        assertThat(run(nine, "-0.1").status()).isEqualTo("accept");
        assertThat(run(nine.subList(1, 9), "0.1").status()).as("nine only").isEqualTo("accept");
    }

    @Test
    void rejectionWinsOverWarningAndRulesAreListedOnce() {
        LabWestgard.Evaluation e = run(zs("3.5"), "3.6");
        assertThat(e.status()).isEqualTo("reject");
        assertThat(e.rules()).containsExactly("1-3s", "2-2s");
    }

    @Test
    void zRoundsToFourPlacesSoExactTwoSdIsExactlyTwo() {
        assertThat(LabWestgard.z(d("104"), d("100"), d("2"))).isEqualByComparingTo("2");
        assertThat(LabWestgard.z(d("106"), d("100"), d("2"))).isEqualByComparingTo("3");
        assertThat(LabWestgard.z(d("100.7"), d("100"), d("0.1"))).isEqualByComparingTo("7");
        assertThat(LabWestgard.z(d("106.001"), d("100"), d("2"))).as("4 dp").isEqualByComparingTo("3.0005");
    }
}
