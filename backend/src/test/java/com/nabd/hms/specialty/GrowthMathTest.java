package com.nabd.hms.specialty;

import com.nabd.hms.specialty.GrowthMath.Lms;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * CLN-053: the LMS maths and the faltering rule boundaries. The LMS rows here are SYNTHETIC (chosen so the answers are checkable by hand); the
 * WHO published-table reference tests need the signed-off WHO tables, which are not in the repository (see the CLN-053 report).
 */
class GrowthMathTest {

    @Test
    void zScoreFollowsTheLmsFormula() {
        assertThat(GrowthMath.zScore(7.0, new Lms(1, 10, 0.1))).isCloseTo(-3.0, within(1e-12)); // (7/10 - 1) / 0.1
        assertThat(GrowthMath.zScore(8, new Lms(2, 8, 0.2))).isCloseTo(0.0, within(1e-12)); // X = M
        assertThat(GrowthMath.zScore(11, new Lms(-0.5, 10, 0.1))).isCloseTo((Math.pow(1.1, -0.5) - 1) / (-0.5 * 0.1), within(1e-12));
        assertThat(GrowthMath.zScore(Math.E * 10, new Lms(0, 10, 0.5))).isCloseTo(2.0, within(1e-12)); // L = 0: ln(X/M) / S
    }

    @Test
    void valueAtInvertsZScore() {
        for (Lms r : new Lms[]{new Lms(1, 10, 0.1), new Lms(-0.3, 9.4, 0.11), new Lms(0, 50, 0.04)}) {
            for (double z : GrowthMath.MAJOR_Z) assertThat(GrowthMath.zScore(GrowthMath.valueAt(z, r), r)).isCloseTo(z, within(1e-9));
        }
    }

    @Test
    void percentileOfZMatchesTheNormalDistribution() {
        assertThat(GrowthMath.percentile(0)).isCloseTo(50.0, within(1e-4));
        assertThat(GrowthMath.percentile(1)).isCloseTo(84.1344746, within(1e-4));
        assertThat(GrowthMath.percentile(-2)).isCloseTo(2.2750132, within(1e-4));
        for (int i = 0; i < 5; i++) assertThat(GrowthMath.percentile(GrowthMath.MAJOR_Z[i])).isCloseTo(GrowthMath.MAJOR_PERCENTILES[i], within(1e-4));
    }

    @Test
    void faltering_ruleBoundaries() {
        assertThat(GrowthMath.zBelowMinus2(-2.0)).as("exactly -2 SD is not below").isFalse();
        assertThat(GrowthMath.zBelowMinus2(-2.01)).isTrue();
        assertThat(GrowthMath.band(2.99)).isEqualTo(0);
        assertThat(GrowthMath.band(3)).isEqualTo(1);
        assertThat(GrowthMath.band(50)).isEqualTo(3);
        assertThat(GrowthMath.band(97)).isEqualTo(5);
        assertThat(GrowthMath.droppedTwoLines(50, 9)).as("the story's example: 50th to 9th").isTrue();
        assertThat(GrowthMath.droppedTwoLines(50, 15)).as("one line (50 to 15) is not two").isFalse();
        assertThat(GrowthMath.droppedTwoLines(50, 14.99)).as("50 to just under the 15th line is two").isTrue();
        assertThat(GrowthMath.droppedTwoLines(9, 50)).as("a rise never alerts").isFalse();
        assertThat(GrowthMath.droppedTwoLines(97, 85)).isFalse();
    }
}
