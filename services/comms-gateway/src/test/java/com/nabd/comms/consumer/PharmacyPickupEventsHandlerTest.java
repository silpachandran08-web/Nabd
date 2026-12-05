package com.nabd.comms.consumer;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** PHL-015 / PHL-031: the consumer claims both events and never throws (a throw would retry and dead-letter an event that needs no action). */
class PharmacyPickupEventsHandlerTest {

    @Test
    void claimsBothPickupEventsAndHandlesThemWithoutSending() {
        PharmacyPickupEventsHandler h = new PharmacyPickupEventsHandler();
        assertThat(h.types()).containsExactlyInAnyOrder("pharmacy.rx.ready_for_pickup.v1", "pharmacy.refill.due.v1");
        assertThatCode(() -> h.handle(new CommsEventHandler.Event("e1", "pharmacy.refill.due.v1", UUID.randomUUID(), "{}"))).doesNotThrowAnyException();
    }
}
