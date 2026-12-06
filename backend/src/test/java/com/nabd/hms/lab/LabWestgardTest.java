package com.nabd.hms.lab;

import com.nabd.hms.lab.LabWestgard.Evaluation;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-054: the Westgard multirule on known sequences (z-scores, oldest first). */
class LabWestgardTest {

    private static List<BigDecimal> z(double... v) {
        List<BigDecimal> l = new ArrayList<>();
        for (double d : v) l.add(BigDecimal.valueOf(d));
        return l;
    }

    private static Evaluation ev(List<BigDecimal> history, double... run) {
        return LabWestgard.evaluate(history, z(run));
    }

    @Test
    void zIsExactAtTheSdBoundary() {
        assertThat(LabWestgard.z(new BigDecimal("104"), new BigDecimal("100"), new BigDecimal("2"))).isEqualByComparingTo("2");
        assertThat(LabWestgard.z(new BigDecimal("104.5"), new BigDecimal("100"), new BigDecimal("2"))).isEqualByComparingTo("2.25");
        assertThat(LabWestgard.z(new BigDecimal("0.3"), BigDecimal.ZERO, new BigDecimal("0.1"))).isEqualByComparingTo("3");
    }

    @Test
    void anInControlRunIsAccepted() {
        assertThat(ev(z(0.4, -0.8, 0.1), 0.5, -0.3)).isEqualTo(new Evaluation("accept", List.of()));
        assertThat(ev(List.of(), 2.0).status()).as("exactly 2 SD is inside").isEqualTo("accept");
        assertThat(ev(List.of(), 3.0).status()).as("exactly 3 SD is not beyond 3 SD").isEqualTo("warn");
    }

    @Test
    void oneValueBeyond2SdIsOnlyAWarning() {
        Evaluation e = ev(z(0.2, -0.5), 2.5);
        assertThat(e.status()).isEqualTo("warn");
        assertThat(e.rules()).containsExactly("1-2s");
        assertThat(ev(List.of(), -2.01).status()).isEqualTo("warn");
    }

    @Test
    void oneValueBeyond3SdRejects13s() {
        assertThat(ev(List.of(), 3.01).rules()).containsExactly("1-3s");
        assertThat(ev(List.of(), -3.5).status()).isEqualTo("reject");
    }

    @Test
    void twoConsecutiveBeyond2SdOnTheSameSideReject22sAcrossRuns() {
        // glucose level 1 mean 100 SD 2: 104.5 then 104.8
        Evaluation first = ev(List.of(), 2.25);
        assertThat(first.status()).isEqualTo("warn");
        Evaluation second = ev(z(2.25), 2.4);
        assertThat(second.status()).isEqualTo("reject");
        assertThat(second.rules()).containsExactly("2-2s");
    }

    @Test
    void twoLevelsOfOneRunBothBeyond2SdReject22s() {
        assertThat(ev(List.of(), 2.1, 2.6).rules()).containsExactly("2-2s");
    }

    @Test
    void twoBeyond2SdOnOppositeSidesIsNot22sButIsR4sInOneRun() {
        assertThat(ev(z(2.3), -2.3).status()).as("different runs, opposite sides").isEqualTo("warn");
        Evaluation r4 = ev(List.of(), 2.4, -2.2);
        assertThat(r4.status()).isEqualTo("reject");
        assertThat(r4.rules()).containsExactly("R-4s");
    }

    @Test
    void fourConsecutiveBeyond1SdOnTheSameSideReject41s() {
        assertThat(ev(z(1.2, 1.5, 1.1), 1.3).rules()).containsExactly("4-1s");
        assertThat(ev(z(1.2, 1.5, 0.9), 1.3).status()).as("one inside breaks the streak").isEqualTo("accept");
        assertThat(ev(z(-1.2, -1.5, -1.1), -1.3).status()).isEqualTo("reject");
        assertThat(ev(z(1.2, -1.5, 1.1), 1.3).status()).as("sides differ").isEqualTo("accept");
    }

    @Test
    void tenConsecutiveOnTheSameSideOfTheMeanReject10x() {
        List<BigDecimal> nine = z(0.2, 0.5, 0.1, 0.4, 0.3, 0.6, 0.2, 0.7, 0.1);
        Evaluation e = ev(nine, 0.3);
        assertThat(e.status()).isEqualTo("reject");
        assertThat(e.rules()).containsExactly("10x");
        assertThat(ev(nine.subList(1, 9), 0.3).status()).as("only nine").isEqualTo("accept");
        assertThat(ev(z(0.2, 0.5, 0.1, 0.4, 0.0, 0.6, 0.2, 0.7, 0.1), 0.3).status()).as("a point on the mean breaks it").isEqualTo("accept");
    }

    @Test
    void severalRulesAreAllReportedAndARejectionHidesTheWarning() {
        Evaluation e = ev(z(2.2), 3.4);
        assertThat(e.status()).isEqualTo("reject");
        assertThat(e.rules()).containsExactly("1-3s", "2-2s");
    }
}
