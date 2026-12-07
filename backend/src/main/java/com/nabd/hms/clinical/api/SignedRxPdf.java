package com.nabd.hms.clinical.api;

import java.util.Optional;
import java.util.UUID;

/**
 * CLN-028: the signed prescription's A4 PDF for the ABDM PrescriptionRecord (the same stored, hash-checked file the doctor prints). A system
 * read: it applies no consent check, so the calling flow must have authorised the disclosure. Runs in the caller's tenant transaction.
 */
public interface SignedRxPdf {

    /** @param sha256 hex SHA-256 of the bytes */
    record Pdf(byte[] bytes, String sha256) {
    }

    /** Empty for a draft, a visit with no prescription, or a revoked one (CLN-023). Rendered and stored on first request, under the prescriber. */
    Optional<Pdf> signedPdf(UUID tenantId, UUID queueEntryId);
}
