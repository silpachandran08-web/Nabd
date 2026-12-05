package com.nabd.hms.specialty;

import com.nabd.hms.specialty.api.RegisterTargets;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-046: the conversion is exact one way and rounded to 2 dp the other, and a target nobody configured never flags. */
class RegisterTargetsTest {

    private static final Map<String, Object> T = Map.of(
            "bp", Map.of("systolicMax", 140, "diastolicMax", 90),
            "glucose", Map.of("fasting", Map.of("min", 70, "max", 130)),
            "hba1c", Map.of("max", 7));

    @Test
    void conversionIsExactAndRoundTrips() {
        assertThat(RegisterTargets.toMgDl(new BigDecimal("5.5"), "mmol_l")).isEqualByComparingTo("99.088");
        assertThat(RegisterTargets.toMgDl(new BigDecimal("99"), "mg_dl")).isEqualByComparingTo("99");
        assertThat(RegisterTargets.toMgDl(new BigDecimal("99"), null)).isEqualByComparingTo("99");
        assertThat(RegisterTargets.fromMgDl(new BigDecimal("99.088"), "mmol_l")).isEqualByComparingTo("5.50");
        assertThat(RegisterTargets.toMgDl(null, "mmol_l")).isNull();
    }

    @Test
    void nothingFlagsWithoutAConfiguredTarget() {
        assertThat(RegisterTargets.bpOut(Map.of(), 200, 120)).isFalse();
        assertThat(RegisterTargets.glucoseOut(Map.of(), new BigDecimal("400"), "fasting")).isFalse();
        assertThat(RegisterTargets.hba1cOut(null, new BigDecimal("12"))).isFalse();
        assertThat(RegisterTargets.flags(Map.of(), 168, 98, new BigDecimal("400"), "mg_dl", "fasting")).isEmpty();
    }

    @Test
    void flagsOnlyOutsideTheBand_andNeverWithoutAContext() {
        assertThat(RegisterTargets.bpOut(T, 168, 98)).isTrue();
        assertThat(RegisterTargets.bpOut(T, 140, 90)).as("on the limit is in range").isFalse();
        assertThat(RegisterTargets.bpOut(T, 120, 95)).as("either number out").isTrue();
        assertThat(RegisterTargets.glucoseOut(T, new BigDecimal("131"), "fasting")).isTrue();
        assertThat(RegisterTargets.glucoseOut(T, new BigDecimal("131"), "random")).as("no random target").isFalse();
        assertThat(RegisterTargets.glucoseOut(T, new BigDecimal("131"), null)).as("no context: widest band").isTrue();
        java.util.Map<String, Object> two = java.util.Map.of("glucose", java.util.Map.of(
                "fasting", java.util.Map.of("min", 70, "max", 130), "random", java.util.Map.of("min", 70, "max", 180)));
        assertThat(RegisterTargets.glucoseOut(two, new BigDecimal("40"), null)).isTrue();
        assertThat(RegisterTargets.glucoseOut(two, new BigDecimal("600"), null)).isTrue();
        assertThat(RegisterTargets.glucoseOut(two, new BigDecimal("100"), null)).isFalse();
        assertThat(RegisterTargets.glucoseOut(two, new BigDecimal("150"), null)).as("in range for random").isFalse();
        assertThat(RegisterTargets.flags(T, null, null, new BigDecimal("7.5"), "mmol_l", "fasting")).hasSize(1); // 135.12 mg/dL
        assertThat(RegisterTargets.hba1cOut(T, new BigDecimal("7.1"))).isTrue();
    }
}
