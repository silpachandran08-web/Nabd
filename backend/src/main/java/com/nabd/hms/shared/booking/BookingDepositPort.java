package com.nabd.hms.shared.booking;

import java.util.Optional;
import java.util.UUID;

/** FIN-021: a booking deposit link for a confirmed booking from a patient channel. Called after the booking committed, never inside a transaction. */
public interface BookingDepositPort {

    record Offer(UUID intentId, String url, long amountMinor, String currency) {
    }

    /** Empty when deposits are off, the patient is not covered by the policy, no gateway is connected, or this booking's deposit is paid. */
    Optional<Offer> offer(UUID tenantId, UUID appointmentId, UUID patientId);

    /**
     * CLN-058: a payment link for a prepaid video consultation: {@code amountMinor} is the doctor's fee, the link and the gateway order
     * expire at {@code expiresAt} (the slot hold). Same held-advance rules as a deposit once paid. Empty when no gateway is connected.
     * Called after the hold committed, never inside a transaction (it calls the gateway).
     */
    Optional<Offer> offerFee(UUID tenantId, UUID appointmentId, UUID patientId, long amountMinor, java.time.Instant expiresAt);

    /** FIN-021-D2: a reschedule gave the booking a new id; its deposit and payment link follow. Runs in the caller's transaction; a repeat does nothing. */
    void appointmentMoved(UUID tenantId, UUID fromAppointmentId, UUID toAppointmentId);
}
