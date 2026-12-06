package com.nabd.hms.identity.api;

import java.util.Optional;
import java.util.UUID;

/**
 * IDC-044: which clinic patient a Person is at one clinic (identity.person_links), for the consent-scoped record adapter. Only the custodian's
 * own patient id is returned, never a link to another clinic. A system read: the calling flow has checked the consent. Never log the arguments.
 */
public interface PersonPatients {

    /** Empty when the Person has no record at that clinic in that region. */
    Optional<UUID> patientAt(String region, UUID personId, UUID tenantId);
}
