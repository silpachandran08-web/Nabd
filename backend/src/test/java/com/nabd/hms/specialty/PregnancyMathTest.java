package com.nabd.hms.specialty;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-056: EDD (Naegele), gestational age, the scan rule and the ANC windows, on fixed dates (leap years included). */
class PregnancyMathTest {

    private static final LocalDate LMP = LocalDate.of(2026, 1, 1);

    @Test
    void naegele_lmp1Jan2026_28dayCycle_isEdd8Oct2026() {
        assertThat(PregnancyMath.eddByLmp(LMP, 28)).isEqualTo(LocalDate.of(2026, 10, 8));
    }

    @Test
    void cycleLength_shiftsTheEddByThePlusMinusDifferenceFrom28() {
        assertThat(PregnancyMath.eddByLmp(LMP, 35)).isEqualTo(LocalDate.of(2026, 10, 15));
        assertThat(PregnancyMath.eddByLmp(LMP, 21)).isEqualTo(LocalDate.of(2026, 10, 1));
    }

    @Test
    void leapYears() {
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2024, 1, 1), 28)).isEqualTo(LocalDate.of(2024, 10, 7));
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2024, 2, 29), 28)).isEqualTo(LocalDate.of(2024, 12, 5));
        assertThat(PregnancyMath.eddByLmp(LocalDate.of(2023, 12, 1), 28)).isEqualTo(LocalDate.of(2024, 9, 6));
    }

    @Test
    void gestationalAge_fromTheWorkingEdd() {
        LocalDate edd = LocalDate.of(2026, 10, 8);
        assertThat(PregnancyMath.gaDays(edd, LMP)).isZero();
        assertThat(PregnancyMath.gaDays(edd, LocalDate.of(2026, 2, 5))).isEqualTo(35); // 5 weeks 0 days
        assertThat(PregnancyMath.gaDays(edd, LocalDate.of(2026, 2, 8))).isEqualTo(38); // 5 weeks 3 days
        assertThat(PregnancyMath.gaDays(edd, edd)).isEqualTo(280);
        assertThat(PregnancyMath.origin(edd)).isEqualTo(LMP);
    }

    @Test
    void scanEdd_replacesLmpEdd_onlyInTheFirstTrimester_andOnlyWhenMoreThan7DaysApart() {
        LocalDate lmpEdd = LocalDate.of(2026, 10, 8);
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, LocalDate.of(2026, 10, 16), 60)).as("8 days apart").isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, LocalDate.of(2026, 9, 30), 60)).as("8 days earlier").isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, LocalDate.of(2026, 10, 15), 60)).as("exactly 7 days").isFalse();
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, LocalDate.of(2026, 10, 16), 97)).as("13w6d").isTrue();
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, LocalDate.of(2026, 10, 16), 98)).as("14w0d is second trimester").isFalse();
        assertThat(PregnancyMath.scanReplacesLmp(lmpEdd, null, 10)).isFalse();
    }

    @Test
    void indiaSchedule_isFourVisits_andTheWindowsAreDatesFromTheWorkingEdd() {
        LocalDate edd = LocalDate.of(2026, 10, 8);
        var visits = PregnancyMath.schedule("IN");
        assertThat(visits).extracting(PregnancyMath.AncVisit::code).containsExactly("ANC1", "ANC2", "ANC3", "ANC4");
        assertThat(PregnancyMath.windowStart(edd, visits.get(0))).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(PregnancyMath.windowEnd(edd, visits.get(0))).isEqualTo(LocalDate.of(2026, 3, 26));
        assertThat(PregnancyMath.windowStart(edd, visits.get(1))).isEqualTo(LocalDate.of(2026, 4, 9));
        assertThat(PregnancyMath.windowEnd(edd, visits.get(1))).isEqualTo(LocalDate.of(2026, 7, 2));
        assertThat(PregnancyMath.windowStart(edd, visits.get(2))).isEqualTo(LocalDate.of(2026, 7, 16));
        assertThat(PregnancyMath.windowEnd(edd, visits.get(2))).isEqualTo(LocalDate.of(2026, 8, 27));
        assertThat(PregnancyMath.windowStart(edd, visits.get(3))).isEqualTo(LocalDate.of(2026, 9, 10));
        assertThat(PregnancyMath.windowEnd(edd, visits.get(3))).isEqualTo(edd);
    }

    @Test
    void marketsWithoutContent_getNoGuessedSchedule() {
        assertThat(PregnancyMath.schedule("SA")).isEmpty();
        assertThat(PregnancyMath.scheduleVersion("SA")).isNull();
    }
}
