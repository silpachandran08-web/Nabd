package com.nabd.hms.clinical;

import com.nabd.hms.shared.UnknownDob;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-033 gate: a counter customer (placeholder dob 1900-01-01) is never treated as a 126-year-old. */
class UnknownDobSafetyTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 6);

    @Test
    void unknownAgeIsNotAssumedAdult() {
        assertThat(DoseWeightPolicy.isAdult(UnknownDob.VALUE, TODAY)).isFalse();
        assertThat(DoseWeightPolicy.isAdult(LocalDate.of(1990, 1, 1), TODAY)).isTrue();
    }

    @Test
    void unknownAgeFemaleStillGetsThePregnancyWarning() {
        assertThat(RxSafetyChecks.pregnancyWarning(SafetyDictionaryFixtures.IN, "Warfarin", "female", UnknownDob.VALUE, TODAY)).isNotNull();
    }
}
