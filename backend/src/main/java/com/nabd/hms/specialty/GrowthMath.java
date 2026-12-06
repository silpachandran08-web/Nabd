package com.nabd.hms.specialty;

/**
 * CLN-053: the LMS growth maths and the faltering rules, pure functions (unit-tested without a database).
 * z = ((X/M)^L - 1) / (L*S), or ln(X/M) / S when L = 0. The percentile is the standard normal CDF of z.
 * Rule thresholds are the story spec's (z below -2, a drop across two major percentile lines) and need CSO sign-off.
 */
final class GrowthMath {

    /** The major percentile lines of the chart, in order; a value's band is how many of these it has reached. */
    static final double[] MAJOR_PERCENTILES = {3, 15, 50, 85, 97};
    /** Standard normal quantiles of the major lines (mathematical constants, not clinical data). */
    static final double[] MAJOR_Z = {-1.8807936081512509, -1.0364333894937898, 0.0, 1.0364333894937898, 1.8807936081512509};

    private GrowthMath() {
    }

    record Lms(double l, double m, double s) {
        /** Linear interpolation between two reference rows; t = 0 is this row, t = 1 is the other. */
        Lms lerp(Lms other, double t) {
            return new Lms(l + (other.l - l) * t, m + (other.m - m) * t, s + (other.s - s) * t);
        }
    }

    static double zScore(double x, Lms r) {
        if (Math.abs(r.l) < 1e-12) return Math.log(x / r.m) / r.s;
        return (Math.pow(x / r.m, r.l) - 1) / (r.l * r.s);
    }

    /** The measurement at a given z on this reference (the chart's reference curves). */
    static double valueAt(double z, Lms r) {
        if (Math.abs(r.l) < 1e-12) return r.m * Math.exp(r.s * z);
        return r.m * Math.pow(1 + r.l * r.s * z, 1 / r.l);
    }

    /** Percentile (0-100) of a z-score. */
    static double percentile(double z) {
        return 100 * 0.5 * erfc(-z / Math.sqrt(2));
    }

    /** Complementary error function, Numerical Recipes erfcc (fractional error below 1.2e-7). */
    private static double erfc(double x) {
        double z = Math.abs(x);
        double t = 1 / (1 + 0.5 * z);
        double r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806 + t * (0.27886807
                + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? r : 2 - r;
    }

    /** How many major percentile lines the percentile has reached: 0 below the 3rd line ... 5 at or above the 97th. */
    static int band(double percentile) {
        int b = 0;
        for (double line : MAJOR_PERCENTILES) if (percentile >= line) b++;
        return b;
    }

    /** Rule 1: z-score below -2 SD. */
    static boolean zBelowMinus2(double z) {
        return z < -2;
    }

    /** Rule 2: the percentile fell across two or more major lines since the previous measurement. */
    static boolean droppedTwoLines(double previousPercentile, double latestPercentile) {
        return band(previousPercentile) - band(latestPercentile) >= 2;
    }
}
