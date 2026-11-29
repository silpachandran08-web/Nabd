package com.nabd.hms.lab;

import com.nabd.hms.lab.LabRangeEvaluator.Flag;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PHL-047: the pure checks of result entry: the stored flag code, the delta check, the measurable range and the calculated tests.
 * No clock, no database. NEEDS LAB REVIEW (clinical content): the formulas, the Friedewald cut-offs and the LOINC codes that
 * find each formula's inputs among an order's tests; the lab director signs these off before go-live.
 */
final class LabResultRules {

    /** A calculation's input, as entered: the value and the unit of the test it came from. */
    record Input(BigDecimal value, String unit) {
    }

    static final String LDL = "LDL_FRIEDEWALD";
    static final String EGFR = "EGFR_CKD_EPI";
    static final String AG = "AG_RATIO";

    static final String TC = "2093-3", HDL = "2085-9", TG = "2571-8", CREATININE = "2160-0", ALBUMIN = "1751-7", PROTEIN = "2885-2";

    /** The LOINC codes a calculation reads, in the order it needs them. */
    static final Map<String, List<String>> INPUTS = Map.of(LDL, List.of(TC, HDL, TG), EGFR, List.of(CREATININE), AG, List.of(ALBUMIN, PROTEIN));

    private static final BigDecimal TG_MAX_MGDL = BigDecimal.valueOf(400);
    private static final BigDecimal TG_MAX_MMOL = new BigDecimal("4.5");
    private static final BigDecimal UMOL_PER_MGDL = new BigDecimal("88.4");

    private LabResultRules() {
    }

    /** What is stored: N, L, H or C; null when no band fitted the patient (nothing is flagged then). */
    static String flagCode(Flag f) {
        return switch (f) {
            case NORMAL -> "N";
            case LOW -> "L";
            case HIGH -> "H";
            case CRITICAL_LOW, CRITICAL_HIGH -> "C";
            case NO_RANGE -> null;
        };
    }

    /** True when the change from the previous value exceeds the absolute or the percentage limit (either one, when both are set). */
    static boolean deltaFails(BigDecimal value, BigDecimal previous, BigDecimal limitAbs, BigDecimal limitPct) {
        BigDecimal change = value.subtract(previous).abs();
        if (limitAbs != null && change.compareTo(limitAbs) > 0) return true;
        // a previous value of zero has no percentage change; only the absolute limit can fire then
        return limitPct != null && previous.signum() != 0
                && change.multiply(BigDecimal.valueOf(100)).compareTo(limitPct.multiply(previous.abs())) > 0;
    }

    static boolean outsideMeasurable(BigDecimal value, BigDecimal low, BigDecimal high) {
        return (low != null && value.compareTo(low) < 0) || (high != null && value.compareTo(high) > 0);
    }

    /** Empty when the formula cannot be applied: an input or the patient's sex or age is missing, the units are not the formula's, or the value is out of its domain. */
    static Optional<BigDecimal> compute(String calculation, Map<String, Input> in, String sex, Integer ageYears, int decimals) {
        Optional<BigDecimal> raw = switch (calculation) {
            case LDL -> ldl(in.get(TC), in.get(HDL), in.get(TG));
            case EGFR -> egfr(in.get(CREATININE), sex, ageYears);
            case AG -> ratio(in.get(ALBUMIN), in.get(PROTEIN));
            default -> Optional.empty();
        };
        return raw.filter(v -> v.signum() >= 0).map(v -> v.setScale(decimals, RoundingMode.HALF_UP));
    }

    private static String unit(Input i) {
        return i.unit() == null ? "" : i.unit().replace(" ", "").toLowerCase(java.util.Locale.ROOT).replace("µ", "u");
    }

    /** Friedewald: LDL = total - HDL - TG/5 in mg/dL, TG/2.2 in mmol/L; not above TG 400 mg/dL (4.5 mmol/L). */
    private static Optional<BigDecimal> ldl(Input tc, Input hdl, Input tg) {
        if (tc == null || hdl == null || tg == null) return Optional.empty();
        String u = unit(tc);
        if (!u.equals(unit(hdl)) || !u.equals(unit(tg))) return Optional.empty();
        BigDecimal divisor, max;
        if (u.equals("mg/dl")) {
            divisor = BigDecimal.valueOf(5);
            max = TG_MAX_MGDL;
        } else if (u.equals("mmol/l")) {
            divisor = new BigDecimal("2.2");
            max = TG_MAX_MMOL;
        } else {
            return Optional.empty();
        }
        if (tg.value().compareTo(max) > 0) return Optional.empty();
        return Optional.of(tc.value().subtract(hdl.value()).subtract(tg.value().divide(divisor, MathContext.DECIMAL64)));
    }

    /** CKD-EPI 2021 (race-free), adults: 142 x min(Scr/k,1)^a x max(Scr/k,1)^-1.200 x 0.9938^age (x 1.012 for women); Scr in mg/dL. */
    private static Optional<BigDecimal> egfr(Input scr, String sex, Integer ageYears) {
        if (scr == null || sex == null || ageYears == null || ageYears < 18 || scr.value().signum() <= 0) return Optional.empty();
        double mgdl;
        switch (unit(scr)) {
            case "mg/dl" -> mgdl = scr.value().doubleValue();
            case "umol/l" -> mgdl = scr.value().divide(UMOL_PER_MGDL, MathContext.DECIMAL64).doubleValue();
            default -> {
                return Optional.empty();
            }
        }
        boolean female = "F".equals(sex);
        double kappa = female ? 0.7 : 0.9, alpha = female ? -0.241 : -0.302, r = mgdl / kappa;
        double e = 142 * Math.pow(Math.min(r, 1), alpha) * Math.pow(Math.max(r, 1), -1.200) * Math.pow(0.9938, ageYears) * (female ? 1.012 : 1);
        return Optional.of(BigDecimal.valueOf(e));
    }

    /** Albumin / globulin, globulin = total protein - albumin; both in one unit. */
    private static Optional<BigDecimal> ratio(Input albumin, Input protein) {
        if (albumin == null || protein == null || !unit(albumin).equals(unit(protein))) return Optional.empty();
        BigDecimal globulin = protein.value().subtract(albumin.value());
        if (globulin.signum() <= 0) return Optional.empty();
        return Optional.of(albumin.value().divide(globulin, MathContext.DECIMAL64));
    }
}
