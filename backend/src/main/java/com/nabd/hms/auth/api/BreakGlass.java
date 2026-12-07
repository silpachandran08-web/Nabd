package com.nabd.hms.auth.api;

import java.util.UUID;

/** The break-glass grant facts other modules need to scope a read (the grant is owned by iam/auth). */
public interface BreakGlass {

    /**
     * The one patient an active break-glass grant names: the grant must belong to this tenant and staff member, not be deactivated,
     * not be expired and name a patient. Anything else (unknown, ended, someone else's, malformed id) is empty: fail closed.
     */
    java.util.Optional<UUID> activePatient(UUID tenantId, UUID staffId, String grantId);
}
