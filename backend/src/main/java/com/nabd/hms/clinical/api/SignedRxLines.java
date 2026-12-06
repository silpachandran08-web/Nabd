package com.nabd.hms.clinical.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** PHL-018: the lines of the signed prescription(s) of one visit, so checkout can offer the in-house ones. */
public interface SignedRxLines {

    /** @param drugId the coded drug master id, null for a free-text line; @param quantity prescribed quantity, null when the doctor set none;
     *  PHL-014: dosage ("1 tab"), frequency ("BD"), duration ("5 days") and sigPattern ("1-0-1") as the doctor typed them, for the proposed quantity;
     *  @param refills dispenses allowed after the first (CLN-024), so the line may be filled quantity x (1 + refills) in all */
    record Line(UUID prescriptionItemId, String drugId, String drugName, BigDecimal quantity, String dosage, String frequency, String duration,
                String sigPattern, int refills) {
    }

    /** Signed lines of the queue entry in the caller's tenant, in prescription order; drafts are never returned. */
    List<Line> forVisit(UUID queueEntryId);

    /** PHL-012: who and when of the visit's signed prescription (one per visit), for the pharmacy worklist. */
    record Signed(UUID prescriptionId, UUID patientId, UUID doctorId, java.time.Instant signedAt) {
    }

    /** The visit's signed prescription in the caller's tenant; empty for a draft or none. */
    java.util.Optional<Signed> signed(UUID queueEntryId);

    /** CLN-010: true when the visit has a prescription with medicines that is still a draft (not signed), so closing the visit must wait. */
    boolean hasUnsignedDraft(UUID queueEntryId);
}
