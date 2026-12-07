package com.nabd.hms.lab;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;

/**
 * PHL-054: the Westgard multirule as a pure function. Points are z-scores ((value - mean) / SD) of ONE analyte on one analyser, oldest
 * first; the levels of a run are consecutive points. Reject rules: 1-3s (one point beyond 3 SD), 2-2s (two consecutive beyond 2 SD on the
 * same side), R-4s (within the run one level beyond +2 SD and another beyond -2 SD), 4-1s (four consecutive beyond 1 SD on the same
 * side), 10x (ten consecutive on the same side of the mean). 1-2s (one point beyond 2 SD) is a warning only and is reported only when
 * the run is not rejected. "Beyond" is strictly greater: a point exactly at 2 SD is inside.
 */
final class LabWestgard {

    static final String W_1_2S = "1-2s", R_1_3S = "1-3s", R_2_2S = "2-2s", R_R_4S = "R-4s", R_4_1S = "4-1s", R_10X = "10x";

    /** accept (no rule), warn (1-2s only) or reject (the rules broken, in the order above). */
    record Evaluation(String status, List<String> rules) {
    }

    private static final BigDecimal ONE = BigDecimal.ONE, TWO = BigDecimal.valueOf(2), THREE = BigDecimal.valueOf(3);

    private LabWestgard() {
    }

    /** z rounded to 4 places, so a value exactly 2 SD away compares as exactly 2. */
    static BigDecimal z(BigDecimal value, BigDecimal mean, BigDecimal sd) {
        return value.subtract(mean).divide(sd, new MathContext(20)).setScale(4, java.math.RoundingMode.HALF_UP);
    }

    /** @param history z-scores before this run, oldest first (already cut at the last corrective action); @param run the z-scores of this run, one per level */
    static Evaluation evaluate(List<BigDecimal> history, List<BigDecimal> run) {
        List<BigDecimal> seq = new ArrayList<>(history);
        List<String> rules = new ArrayList<>();
        boolean warn = false;
        for (BigDecimal z : run) {
            seq.add(z);
            if (z.abs().compareTo(THREE) > 0) add(rules, R_1_3S);
            if (z.abs().compareTo(TWO) > 0) warn = true;
            if (sameSide(seq, 2, TWO)) add(rules, R_2_2S);
            if (sameSide(seq, 4, ONE)) add(rules, R_4_1S);
            if (sameSide(seq, 10, BigDecimal.ZERO)) add(rules, R_10X);
        }
        if (run.stream().anyMatch(z -> z.compareTo(TWO) > 0) && run.stream().anyMatch(z -> z.compareTo(TWO.negate()) < 0)) add(rules, R_R_4S);
        if (!rules.isEmpty()) return new Evaluation("reject", List.copyOf(rules));
        return warn ? new Evaluation("warn", List.of(W_1_2S)) : new Evaluation("accept", List.of());
    }

    /** the last n points all beyond limit on the same side (limit 0 = the same side of the mean, a point on the mean breaks the streak). */
    private static boolean sameSide(List<BigDecimal> seq, int n, BigDecimal limit) {
        if (seq.size() < n) return false;
        List<BigDecimal> tail = seq.subList(seq.size() - n, seq.size());
        return tail.stream().allMatch(z -> z.compareTo(limit) > 0) || tail.stream().allMatch(z -> z.compareTo(limit.negate()) < 0);
    }

    private static void add(List<String> rules, String r) {
        if (!rules.contains(r)) rules.add(r);
    }
}
