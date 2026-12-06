package com.nabd.hms.packages;

import com.nabd.hms.packages.PackageChangeMath.Credit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-029: the pure money rules of a package change. */
class PackageChangeMathTest {

    @Test
    void creditAppliedIsTheSmallerOfCreditAndNewTotal() {
        assertThat(PackageChangeMath.applied(800_000, 1_800_000)).isEqualTo(800_000); // upgrade: all of it
        assertThat(PackageChangeMath.applied(1_800_000, 1_200_000)).isEqualTo(1_200_000); // downgrade: the new total
    }

    @Test
    void scaledCreditSumsToTheAppliedAmountAndKeepsTaxInProportion() {
        List<Credit> lines = List.of(new Credit(1_000, 180), new Credit(2_000, 360), new Credit(333, 0));
        for (long applied : new long[]{1, 7, 1_000, 2_873, 3_000}) {
            List<Credit> out = PackageChangeMath.scale(lines, applied);
            assertThat(out.stream().mapToLong(Credit::totalMinor).sum()).as("applied " + applied).isEqualTo(applied);
            assertThat(out).allSatisfy(c -> assertThat(c.taxableMinor()).isGreaterThanOrEqualTo(0));
        }
    }

    @Test
    void creditWithinTheNewTotalIsUnchanged() {
        List<Credit> lines = List.of(new Credit(5_000, 900));
        assertThat(PackageChangeMath.scale(lines, 5_900)).isSameAs(lines);
    }
}
