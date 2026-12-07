package com.nabd.hms.common;

import java.util.UUID;

/** PLG-OTP: mints the first session of a self-serve trial owner into the clinic provisioned for them (implemented by owner, used by platform.trial). */
public interface TrialOwnerSessions {

    /** A staff-shaped token pair for the owner's workspace; 404 when the owner does not own that clinic. */
    Object enter(UUID ownerId, UUID tenantId, String ip, String device, String userAgent);
}
