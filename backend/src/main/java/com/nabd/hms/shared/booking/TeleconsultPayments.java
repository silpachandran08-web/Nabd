package com.nabd.hms.shared.booking;

import java.util.UUID;

/**
 * CLN-058: told by billing, inside the payment transaction, that the payment link of a video-consultation hold was paid. The scheduling
 * module turns the hold into a booked visit. Nothing else happens here: messages are sent later by a job, so a missing template can
 * never roll a received payment back. A payment for an appointment that is not a held video slot does nothing.
 */
public interface TeleconsultPayments {

    void paid(UUID tenantId, UUID appointmentId);
}
