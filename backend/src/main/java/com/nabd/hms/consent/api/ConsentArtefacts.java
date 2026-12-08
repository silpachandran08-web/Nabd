package com.nabd.hms.consent.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-040: the consent artefact lifecycle (doc 07 s3): REQUESTED, PATIENT_APPROVED, DOCTOR_APPROVED, ACTIVE, EXPIRED | REVOKED, plus DENIED and
 * CANCELLED. The request, approval, activation and revocation endpoints belong to IDC-041..052; they call this. Every method acts for the
 * caller's facility (the tenant already bound by the request) and only on an artefact that facility is a party to, else 404. An
 * illegal transition is 409 'illegal-transition'; widening is 422 'widening-forbidden'. Never widening, never re-opening a closed artefact.
 */
public interface ConsentArtefacts {

    /** The requesting facility is the caller's. {@code categories} are opaque tokens (a-z0-9_.-): this layer does not fix a vocabulary. */
    record RequestCmd(UUID personId, UUID providingTenantId, String purposeCode, List<String> categories, Instant validUntil, boolean breakGlass,
                      Instant reviewDueAt, String storageMode, Instant dataEraseAt, Integer maxAccessCount) {
    }

    record Created(UUID id, String publicRef, String bodyHash) {
    }

    record Activated(String publicRef, Instant validUntil, String signatureJws, String kid) {
    }

    /** IDC-044: the artefact as it stands now, for the providing facility's adapter to re-check before it discloses (PEP 2). */
    record Standing(UUID id, String publicRef, String region, UUID personId, UUID requestingTenantId, UUID providingTenantId, String status,
                    List<String> categories, Instant validUntil, Integer maxAccessCount, int accessCount) {
    }

    /**
     * IDC-058: an ABDM consent the patient granted in her PHR app, mirrored for the HIP clinic (the caller's facility). {@code scopeJson} is what ABDM
     * granted (hiTypes, dateRange, expiry, hiu, careContexts) and becomes part of the signed body. The mirror starts PATIENT_APPROVED (her ABDM approval
     * is the patient step); the doctor approval and activation are the ordinary ones. Idempotent per externalRef: a repeat returns the stored artefact and
     * changes nothing (a mirror is never widened); the same externalRef for another person is 404.
     */
    record MirrorCmd(UUID personId, String externalRef, String purposeCode, List<String> categories, Instant validUntil, String scopeJson) {
    }

    record Mirrored(UUID id, String publicRef, String bodyHash, boolean created) {
    }

    record External(UUID id, String publicRef, UUID personId, String status, List<String> categories, Instant validUntil, String bodyHash, String scopeJson) {
    }

    Mirrored mirrorExternal(MirrorCmd cmd);

    java.util.Optional<External> externalOf(String externalRef);

    /** ABDM revoked (REVOKED) or let the consent lapse (EXPIRED): closes the mirror whatever open status it is in; a closed one is returned unchanged. */
    String closeExternal(UUID id, String status);

    Created request(UUID staffId, RequestCmd cmd);

    /** capacity PATIENT or DOCTOR; the doctor's approval is the providing facility's. Returns the new status. */
    String approve(UUID id, String capacity, UUID approverRef, String channel, String bodyHash);

    String deny(UUID id, String capacity, UUID approverRef, String channel);

    String cancel(UUID id, UUID staffId);

    /** The providing facility narrows the categories; the body is re-hashed and the patient is notified (consent.artefact.narrowed.v1). Returns the new body hash. */
    String narrow(UUID id, UUID staffId, List<String> categories);

    Activated activate(UUID id);

    String revoke(UUID id, String actorType, UUID actorRef);

    String expire(UUID id);

    /** One disclosure under the artefact (access_log + consent_events); returns the new access count. */
    int recordAccess(UUID id, UUID actorRef);

    /** The artefact's current standing; 404 unless the caller's facility is a party. Reads only, writes nothing. */
    Standing standing(UUID id);
}
