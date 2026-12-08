package com.nabd.hms.specialty.api;

import java.util.Optional;
import java.util.UUID;

/** CLN-048: the clinic's post-care wording for a recorded procedure session. Runs in the caller's transaction and bound tenant. */
public interface ProcedurePostCare {

    record Text(UUID patientId, UUID queueEntryId, String procedureName, String postCare) {
    }

    /** Empty when the session is unknown in this tenant or its procedure has no post-care text. */
    Optional<Text> forSession(UUID tenantId, UUID sessionId);
}
