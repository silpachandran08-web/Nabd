package com.nabd.hms.packages;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIN-026: schedule generation, remainder rule. */
class Fin026PackageInstalmentScheduleTest {

    private static final LocalDate DAY0 = LocalDate.of(2026, 12, 1);

    @Test
    void fifteenThousandOnFourIsFourEqualPartsOnDays0_30_60_90() {
        List<PackageInstalmentSchedule.Part> s = PackageInstalmentSchedule.of(1_500_000, 4, 30, DAY0);
        assertThat(s).extracting(PackageInstalmentSchedule.Part::amountMinor).containsExactly(375_000L, 375_000L, 375_000L, 375_000L);
        assertThat(s).extracting(PackageInstalmentSchedule.Part::dueOn)
                .containsExactly(DAY0, DAY0.plusDays(30), DAY0.plusDays(60), DAY0.plusDays(90));
    }

    @Test
    void remainderGoesOnTheFirstAndPartsAlwaysSumToTheTotal() {
        List<PackageInstalmentSchedule.Part> s = PackageInstalmentSchedule.of(1_000_001, 3, 30, DAY0);
        assertThat(s).extracting(PackageInstalmentSchedule.Part::amountMinor).containsExactly(333_335L, 333_333L, 333_333L);
        assertThat(s.stream().mapToLong(PackageInstalmentSchedule.Part::amountMinor).sum()).isEqualTo(1_000_001L);
    }

    @Test
    void refusesOneOrFiveInstalmentsAndATotalTooSmallToSplit() {
        assertThatThrownBy(() -> PackageInstalmentSchedule.of(1000, 1, 30, DAY0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PackageInstalmentSchedule.of(1000, 5, 30, DAY0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PackageInstalmentSchedule.of(3, 4, 30, DAY0)).isInstanceOf(IllegalArgumentException.class);
    }
}
