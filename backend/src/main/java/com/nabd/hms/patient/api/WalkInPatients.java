package com.nabd.hms.patient.api;

import java.util.List;
import java.util.UUID;

/**
 * PHL-057: what the lab front desk may ask of the patient register at a walk-in: find a returning patient by phone, or register a new
 * adult with the four fields the desk has to hand. Run inside the caller's tenant transaction.
 */
public interface WalkInPatients {

    record Match(UUID id, String name, String mrn, String gender, int ageYears) {
    }

    /** Active patients on the phone (typed as the desk types it), at most 5; empty when it is not a valid phone for the clinic's country. */
    List<Match> findByPhone(UUID tenantId, String phone);

    /** @return the new patient's id; 409 possible-duplicate-patient unless confirmedNotDuplicate; 400 for an age under 19 */
    UUID register(UUID tenantId, UUID staffId, String name, String phone, int ageYears, String gender, boolean confirmedNotDuplicate);
}
