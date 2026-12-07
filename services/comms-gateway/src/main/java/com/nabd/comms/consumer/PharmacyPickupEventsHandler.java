package com.nabd.comms.consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * PHL-015 / PHL-031: Core's pharmacy.rx.ready_for_pickup.v1 and pharmacy.refill.due.v1 tell the gateway a pickup or refill message was
 * asked for. The message itself already travels as comms.notification.requested.v1 (purposes rx_balance_ready, refill_reminder,
 * refill_visit_reminder, refill_ready), so sending again here would message the patient twice: this consumer only records that the event
 * arrived (ids never logged beyond the event id, no PHI) and is the place for a patient-app push when one exists.
 */
@Component
public class PharmacyPickupEventsHandler implements CommsEventHandler {

    static final String READY_FOR_PICKUP = "pharmacy.rx.ready_for_pickup.v1";
    static final String REFILL_DUE = "pharmacy.refill.due.v1";
    private static final Logger log = LoggerFactory.getLogger(PharmacyPickupEventsHandler.class);

    @Override
    public Set<String> types() {
        return Set.of(READY_FOR_PICKUP, REFILL_DUE);
    }

    @Override
    public void handle(Event event) {
        log.info("pharmacy pickup event {} {} received; delivery is through comms.notification.requested.v1", event.type(), event.id());
    }
}
