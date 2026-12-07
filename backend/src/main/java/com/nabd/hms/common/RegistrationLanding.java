package com.nabd.hms.common;

import java.util.UUID;

/**
 * PLG-LIVE: where a registration number the owner submits lands in the table that already owns it (staff, pharmacy settings, lab
 * settings), so the number is never copied into a second place that can drift. One implementation per owning module; runs in the
 * caller's tenant transaction.
 */
public interface RegistrationLanding {

    boolean supports(String kind);

    /** @param staffId the clinician an nmc_reg / state_council_reg belongs to, null for the other kinds; @param slot the licence form key for a drug licence, else null */
    void land(String kind, UUID staffId, String slot, String number);
}
