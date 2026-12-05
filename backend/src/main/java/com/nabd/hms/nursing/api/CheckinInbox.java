package com.nabd.hms.nursing.api;

import java.util.UUID;

/** COM-046: called by engagement inside its reply transaction (clinic bound). */
public interface CheckinInbox {

    /** Opens one routine nurse-inbox item for a "Not well" check-in reply, linked to the visit. Idempotent per check-in. */
    void openForCheckin(UUID tenantId, UUID patientId, UUID encounterId, UUID checkinId);
}
