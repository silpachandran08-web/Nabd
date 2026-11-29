package com.nabd.hms.lab;

import com.nabd.hms.lab.LabRangeEvaluator.Flag;
import com.nabd.hms.lab.LabResultRules.Input;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-047: the pure rules of result entry: flag codes, delta check, measurable range and the calculated tests. */
class LabResultRulesTest {

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    private static Input mgdl(String v) {
        return new Input(d(v), "mg/dL");
    }

    @Test
    void flagCodesAreNHLAndCriticalIsC() {
        assertThat(LabResultRules.flagCode(Flag.NORMAL)).isEqualTo("N");
        assertThat(LabResultRules.flagCode(Flag.LOW)).isEqualTo("L");
        assertThat(LabResultRules.flagCode(Flag.HIGH)).isEqualTo("H");
        assertThat(LabResultRules.flagCode(Flag.CRITICAL_LOW)).isEqualTo("C");
        assertThat(LabResultRules.flagCode(Flag.CRITICAL_HIGH)).isEqualTo("C");
        assertThat(LabResultRules.flagCode(Flag.NO_RANGE)).isNull();
    }

    @Test
    void deltaFailsOnlyBeyondTheLimit() {
        // AC2: 1.0 -> 2.1 is +110%, limit 50%
        assertThat(LabResultRules.deltaFails(d("2.1"), d("1.0"), null, d("50"))).isTrue();
        assertThat(LabResultRules.deltaFails(d("1.5"), d("1.0"), null, d("50"))).as("exactly the limit passes").isFalse();
        assertThat(LabResultRules.deltaFails(d("0.4"), d("1.0"), null, d("50"))).as("a fall counts too").isTrue();
        assertThat(LabResultRules.deltaFails(d("1.2"), d("1.0"), d("0.1"), null)).as("absolute limit").isTrue();
        assertThat(LabResultRules.deltaFails(d("1.2"), d("1.0"), d("0.1"), d("50"))).as("either limit fires").isTrue();
        assertThat(LabResultRules.deltaFails(d("1.05"), d("1.0"), d("0.1"), d("50"))).isFalse();
        assertThat(LabResultRules.deltaFails(d("5"), d("0"), null, d("50"))).as("no percentage from zero").isFalse();
        assertThat(LabResultRules.deltaFails(d("5"), d("0"), d("1"), d("50"))).isTrue();
    }

    @Test
    void measurableRangeIsInclusiveAndOpenWhenALimitIsMissing() {
        assertThat(LabResultRules.outsideMeasurable(d("500"), d("5"), d("500"))).isFalse();
        assertThat(LabResultRules.outsideMeasurable(d("500.1"), d("5"), d("500"))).isTrue();
        assertThat(LabResultRules.outsideMeasurable(d("4.9"), d("5"), d("500"))).isTrue();
        assertThat(LabResultRules.outsideMeasurable(d("9999"), null, null)).isFalse();
    }

    @Test
    void friedewaldMgdlAndNotAboveTg400() {
        Map<String, Input> in = Map.of(LabResultRules.TC, mgdl("200"), LabResultRules.HDL, mgdl("50"), LabResultRules.TG, mgdl("150"));
        assertThat(LabResultRules.compute(LabResultRules.LDL, in, "M", 40, 0)).contains(d("120"));
        Map<String, Input> edge = Map.of(LabResultRules.TC, mgdl("250"), LabResultRules.HDL, mgdl("50"), LabResultRules.TG, mgdl("400"));
        assertThat(LabResultRules.compute(LabResultRules.LDL, edge, "M", 40, 1)).as("TG 400 is still allowed").contains(d("120.0"));
        Map<String, Input> high = Map.of(LabResultRules.TC, mgdl("250"), LabResultRules.HDL, mgdl("50"), LabResultRules.TG, mgdl("401"));
        assertThat(LabResultRules.compute(LabResultRules.LDL, high, "M", 40, 1)).as("TG > 400").isEmpty();
    }

    @Test
    void friedewaldMmolAndMismatchedUnits() {
        Input tc = new Input(d("5.2"), "mmol/L"), hdl = new Input(d("1.2"), "mmol/L"), tg = new Input(d("2.2"), "mmol/L");
        assertThat(LabResultRules.compute(LabResultRules.LDL, Map.of(LabResultRules.TC, tc, LabResultRules.HDL, hdl, LabResultRules.TG, tg), null, null, 1))
                .contains(d("3.0"));
        assertThat(LabResultRules.compute(LabResultRules.LDL, Map.of(LabResultRules.TC, tc, LabResultRules.HDL, hdl, LabResultRules.TG, mgdl("150")), null, null, 1))
                .as("units differ").isEmpty();
        assertThat(LabResultRules.compute(LabResultRules.LDL, Map.of(LabResultRules.TC, tc, LabResultRules.HDL, hdl), null, null, 1)).as("TG missing").isEmpty();
    }

    @Test
    void egfrCkdEpi2021() {
        Optional<BigDecimal> man = LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("1.0")), "M", 50, 1);
        assertThat(man).contains(d("91.7"));
        Optional<BigDecimal> woman = LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("0.8")), "F", 40, 1);
        assertThat(woman).contains(d("95.5"));
        Optional<BigDecimal> high = LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("2.1")), "M", 50, 1);
        assertThat(high).contains(d("37.6"));
        assertThat(LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, new Input(d("88.4"), "umol/L")), "M", 50, 1))
                .as("umol/L is converted").isEqualTo(LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("1.0")), "M", 50, 1));
        assertThat(LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("1.0")), "M", 12, 1)).as("adults only").isEmpty();
        assertThat(LabResultRules.compute(LabResultRules.EGFR, Map.of(LabResultRules.CREATININE, mgdl("1.0")), null, 50, 1)).as("sex unknown").isEmpty();
    }

    @Test
    void albuminGlobulinRatio() {
        Map<String, Input> in = Map.of(LabResultRules.ALBUMIN, new Input(d("4.0"), "g/dL"), LabResultRules.PROTEIN, new Input(d("7.0"), "g/dL"));
        assertThat(LabResultRules.compute(LabResultRules.AG, in, null, null, 2)).contains(d("1.33"));
        Map<String, Input> none = Map.of(LabResultRules.ALBUMIN, new Input(d("7.0"), "g/dL"), LabResultRules.PROTEIN, new Input(d("7.0"), "g/dL"));
        assertThat(LabResultRules.compute(LabResultRules.AG, none, null, null, 2)).as("no globulin").isEmpty();
    }
}
