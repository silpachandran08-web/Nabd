package com.nabd.hms.patient.api;

import java.time.Instant;
import java.util.UUID;

/**
 * FIN-035: an OTP-protected secure link (IDC-015) to an available file of the bound tenant, sent to the patient or their guardian.
 * Same rules as POST /v1/secure-links: the file must be bound to a processable patient and the recipient must be that patient,
 * their guardian or a GUARDIAN-scope caregiver (403 recipient-not-allowed otherwise). Runs in the caller's transaction.
 */
public interface SecureDocumentLinks {

    record Issued(UUID linkId, Instant expiresAt) {
    }

    Issued issueForFile(UUID staffId, String ip, UUID fileId, UUID recipientPatientId, String language);

    /** PHL-049: ends every open link to this file at once (a superseded lab report). Returns how many links were ended. */
    int expireForFile(UUID fileId);

    /** COM-044: a link to the patient's package card (document type package_card), sent to the patient only. The caller sends it
     * (purpose package_card), so nothing is messaged here. Empty when the patient has no phone, is not active or has no
     * processing consent. {@code url} carries the one-time-shown token: put it only in the message. */
    record CardLink(UUID linkId, String url, String firstName) {
    }

    java.util.Optional<CardLink> issuePackageCard(UUID staffId, UUID instanceId, UUID patientId);

    /** FIN-030: like {@link #issuePackageCard} but for a stored file (document type document), sent to the patient only; the caller
     * sends the message. Empty when the patient has no phone, is not active or has no processing consent. */
    java.util.Optional<CardLink> issueFileLink(UUID staffId, UUID fileId, UUID patientId);

    /** COM-045: true when the patient has a phone, is active and has processing consent, so a link can be issued to them. */
    boolean canReceiveLinks(UUID patientId);
}
