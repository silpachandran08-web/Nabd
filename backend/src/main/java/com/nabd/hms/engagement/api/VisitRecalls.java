package com.nabd.hms.engagement.api;

import org.springframework.security.oauth2.jwt.Jwt;

import java.util.UUID;

/** CLN-010: the follow-up chosen when a visit is closed from the phone becomes the visit's recall order (COM-052 rules apply). */
public interface VisitRecalls {

    /** Creates the visit's recall order due in {@code inDays}; does nothing when the visit already has one. Same gates as POST /encounters/{id}/recall-orders. */
    void setFollowUp(UUID tenantId, UUID staffId, Jwt jwt, UUID visitId, int inDays, String reasonCode);
}
