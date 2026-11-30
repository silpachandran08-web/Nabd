package com.nabd.hms.shared.booking;

import java.util.Optional;
import java.util.UUID;

/** FIN-021: a booking deposit link for a confirmed booking from a patient channel. Called after the booking committed, never inside a transaction. */
public interface BookingDepositPort {

    record Offer(UUID intentId, String url, long amountMinor, String currency) {
    }

    /** Empty when deposits are off, the patient is not covered by the policy, no gateway is connected, or this booking's deposit is paid. */
    Optional<Offer> offer(UUID tenantId, UUID appointmentId, UUID patientId);
}
