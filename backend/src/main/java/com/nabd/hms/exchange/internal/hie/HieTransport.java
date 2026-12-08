package com.nabd.hms.exchange.internal.hie;

import java.util.UUID;

/**
 * PHL-051: the one outbound door to a health exchange. The submission worker calls it OUTSIDE any database transaction. Delivery is at least
 * once, so a receiver sees a repeated {@code controlId} for a retried message and must treat it as the same message. Implementations never log the body.
 *
 * <p>Kind of message by target: {@code abdm} = a JSON care-context link (the HIP side of ABDM M2; the FHIR bundle itself is pulled later through
 * the consent-scoped adapter), {@code nabidh}/{@code malaffi}/{@code ksa} = an HL7 v2 ORU^R01 message.
 */
public interface HieTransport {

    /** @param controlId MSH-10 for HL7, the care-context reference for ABDM; @param body the message, PHI: never log it */
    record Message(UUID tenantId, String target, String contentType, String controlId, String body) {
    }

    /** @param accepted true when the receiver acknowledged (HL7 AA/CA, ABDM 2xx); @param reference the receiver's own reference, null if none; @param error a short reason without PHI */
    record Ack(boolean accepted, String reference, String error) {
        public static Ack ok(String reference) {
            return new Ack(true, reference, null);
        }

        public static Ack failed(String error) {
            return new Ack(false, null, error);
        }
    }

    /** Never throws for a receiver's refusal (return {@link Ack#failed}); a thrown exception is also treated as a failed attempt. */
    Ack send(Message message);
}
