package com.nabd.hms.specialty;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** W14 QA-B (G01-G03): independent checks of the pregnancy date maths on fixed dates. */
class W14QaBPregnancyMathTest {

    @Test
    void g01_naegeleSpecExampleAndCycleAdjustment() {
        LocalDate lmp = LocalDate.of(2026, 1, 1);
        assertThat(PregnancyMath.eddByLmp(lmp, 28)).isEqualTo(LocalDate.of(2026, 10, 8));
        for (int cycle : List.of(21, 28, 35, 45)) {
            assertThat(PregnancyMath.eddByLmp(lmp, cycle)).isEqualTo(LocalDate.of(2026, 10, 8).plusDays(cycle - 28));
        }
    }

    @Test
    void g01_leapYearDatesAgainstTheCalendarFormOfNaegele() {
        // Naegele's calendar form: +7 days, -3 months, +1 year. The code uses +280 days; they may differ by a day or two across month lengths.
        int diff = 0;
        long maxAbs = 0;
        for (LocalDate d = LocalDate.of(2023, 1, 1); d.isBefore(LocalDate.of(2025, 12, 31)); d = d.plusDays(1)) {
            LocalDate cal = d.plusDays(7).minusMonths(3).plusYears(1);
            LocalDate code = PregnancyMath.eddByLmp(d, 28);
            long delta = java.time.temporal.ChronoUnit.DAYS.between(cal, code);
            if (delta != 0) diff++;
            maxAbs = Math.max(maxAbs, Math.abs(delta));
        }
        System.out.println("W14QAB G01 calendar-Naegele vs +280: differing days=" + diff + " maxAbsDelta=" + maxAbs);
        assertThat(maxAbs).as("the two forms of the rule never differ by more than 3 days").isLessThanOrEqualTo(3);
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2024, 2, 29), 28)).isEqualTo(LocalDate.of(2024, 12, 5));
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2023, 6, 1), 28)).isEqualTo(LocalDate.of(2024, 3, 7));
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2023, 12, 31), 28)).isEqualTo(LocalDate.of(2024, 10, 6));
    }

    @Test
    void g02_scanRuleBoundaries() {
        LocalDate eddLmp = LocalDate.of(2026, 10, 8);
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.plusDays(7), 50)).as("exactly 7 days is not more than 7").isFalse();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.plusDays(8), 50)).isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.minusDays(8), 50)).as("earlier scan EDD counts the same").isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.minusDays(7), 50)).isFalse();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.plusDays(8), 97)).as("13 weeks 6 days is still the first trimester").isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, eddLmp.plusDays(8), 98)).as("14 weeks 0 days is not").isFalse();
        assertThat(PregnancyMath.scanReplacesLmp(eddLmp, null, 50)).isFalse();
    }

    @Test
    void g03_ancWindowsFollowTheWorkingEddAndMoveWithIt() {
        LocalDate edd = LocalDate.of(2026, 10, 8);
        LocalDate origin = LocalDate.of(2026, 1, 1);
        List<PregnancyMath.AncVisit> s = PregnancyMath.schedule("IN");
        assertThat(s).extracting(PregnancyMath.AncVisit::code).containsExactly("ANC1", "ANC2", "ANC3", "ANC4");
        assertThat(PregnancyMath.windowStart(edd, s.get(0))).isEqualTo(origin);
        assertThat(PregnancyMath.windowEnd(edd, s.get(0))).isEqualTo(origin.plusWeeks(12));
        assertThat(PregnancyMath.windowStart(edd, s.get(1))).isEqualTo(origin.plusWeeks(14));
        assertThat(PregnancyMath.windowEnd(edd, s.get(1))).isEqualTo(origin.plusWeeks(26));
        assertThat(PregnancyMath.windowStart(edd, s.get(2))).isEqualTo(origin.plusWeeks(28));
        assertThat(PregnancyMath.windowEnd(edd, s.get(2))).isEqualTo(origin.plusWeeks(34));
        assertThat(PregnancyMath.windowStart(edd, s.get(3))).isEqualTo(origin.plusWeeks(36));
        assertThat(PregnancyMath.windowEnd(edd, s.get(3))).isEqualTo(edd);
        LocalDate moved = edd.plusDays(10);
        assertThat(PregnancyMath.windowStart(moved, s.get(0))).isEqualTo(origin.plusDays(10));
        // a market with no signed-off content generates nothing rather than a guessed schedule
        assertThat(PregnancyMath.schedule("SA")).isEmpty();
        assertThat(PregnancyMath.scheduleVersion("SA")).isNull();
        // leap-year pregnancy: origin 29 Feb 2024
        assertThat(PregnancyMath.windowStart(LocalDate.of(2024, 12, 5), s.get(0))).isEqualTo(LocalDate.of(2024, 2, 29));
        assertThat(PregnancyMath.windowEnd(LocalDate.of(2024, 12, 5), s.get(0))).isEqualTo(LocalDate.of(2024, 5, 23));
    }

    @Test
    void gaDaysAcrossTheTerm() {
        LocalDate edd = LocalDate.of(2026, 10, 8);
        assertThat(PregnancyMath.gaDays(edd, edd.plusDays(14))).as("post-term is simply more than 280").isEqualTo(294);
        assertThat(PregnancyMath.gaDays(edd, edd.minusDays(280))).isZero();
    }
}
