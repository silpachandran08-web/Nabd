package com.nabd.hms.pharmacy;

import com.nabd.hms.shared.notify.InboundButtonListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.UUID;

/**
 * PHL-015 / PHL-031: the "Refill please" quick reply on a refill reminder lands in the pharmacy's refill lane. Same path as the delay-message
 * buttons: messaging calls this inside the clinic-bound transaction of the inbound message. Consent is not needed to record the patient's own
 * request; the "packed" message that follows is sent through the notification port, which checks consent and opt-out. Ids only in the log.
 */
@Component
class RefillTapListener implements InboundButtonListener {

    static final String PAYLOAD = "REFILL_PLEASE";
    private static final Logger log = LoggerFactory.getLogger(RefillTapListener.class);

    private final RefillService refills;

    RefillTapListener(RefillService refills) {
        this.refills = refills;
    }

    @Override
    public void onButton(UUID patientId, String payload) {
        if (!PAYLOAD.equals(payload.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_"))) {
            return;
        }
        if (!refills.requestFromTap(patientId)) {
            log.info("refill tap from patient {} had no reminded self-serve refill to request", patientId);
        }
    }
}
