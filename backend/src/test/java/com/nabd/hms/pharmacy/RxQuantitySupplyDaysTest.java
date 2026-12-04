package com.nabd.hms.pharmacy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-031: days of supply = quantity / daily dose, rounded down; unreadable doses give none. */
class RxQuantitySupplyDaysTest {

    @Test
    void thirtyAtOneADayLastThirtyDaysAndBdHalvesIt() {
        assertThat(RxQuantity.supplyDays(30, "1 tab", "OD", null)).isEqualTo(30);
        assertThat(RxQuantity.supplyDays(30, "1 tab", "BD", null)).isEqualTo(15);
        assertThat(RxQuantity.supplyDays(10, "1 tab", "TDS", null)).isEqualTo(3);
        assertThat(RxQuantity.supplyDays(30, null, null, "1-0-1")).isEqualTo(15);
    }

    @Test
    void unreadableOrAsNeededDosesHaveNoSupplyEstimate() {
        assertThat(RxQuantity.supplyDays(30, "1 tab", "SOS", null)).isNull();
        assertThat(RxQuantity.supplyDays(0, "1 tab", "OD", null)).isNull();
        assertThat(RxQuantity.supplyDays(30, "some", "weird", null)).isNull();
    }
}
