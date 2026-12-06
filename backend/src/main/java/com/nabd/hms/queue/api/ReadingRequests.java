package com.nabd.hms.queue.api;

import java.time.Instant;
import java.util.UUID;

/**
 * CLN-049: lets the specialty module ask reception for a follow-up reading (a patch test's 48 h and 72 h readings) without
 * scheduling SQL living in specialty. Runs in the caller's transaction, bound to the clinic.
 */
public interface ReadingRequests {

    /** The request's duration in minutes. */
    int MINUTES = 15;

    /**
     * Files a held booking request (appointment status 'requested', review reason patch_test_reading) with the doctor from {@code start};
     * when the doctor already has that time held it moves to the next free quarter hour (at most eight tries, then 409). Returns the appointment id.
     */
    UUID requestReading(UUID patientId, UUID doctorId, Instant start);
}
