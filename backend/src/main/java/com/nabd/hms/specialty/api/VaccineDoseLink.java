package com.nabd.hms.specialty.api;

import java.time.LocalDate;
import java.util.UUID;

/** CLN-052: ties a nurse's vaccine record to the child's schedule dose. Runs in the caller's transaction and bound tenant. */
public interface VaccineDoseLink {

    /**
     * Call before inserting the record: locks the dose row.
     * @throws com.nabd.hms.common.ApiException 400 unknown-dose (no such dose in the child's calendar), 409 DOSE_ALREADY_GIVEN
     */
    void claim(UUID patientId, String doseCode);

    /** Call after the record is inserted: the dose becomes given and the child's later doses recompute from the interval rules. */
    void markGiven(UUID patientId, String doseCode, UUID vaccineRecordId, LocalDate givenOn);
}
