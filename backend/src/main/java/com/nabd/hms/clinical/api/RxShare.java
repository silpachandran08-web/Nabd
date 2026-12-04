package com.nabd.hms.clinical.api;

import com.nabd.hms.patient.api.SecureDocumentLinks;

import java.util.UUID;

/** CLN-010: send the visit's signed prescription PDF to the patient as an IDC-015 secure link (the message carries no drug names). */
public interface RxShare {

    /** Runs in the caller's tenant transaction; 404/409 when the visit has no signed, unrevoked prescription. */
    SecureDocumentLinks.Issued sendSignedRx(UUID tenantId, UUID staffId, UUID queueEntryId, String language, String ip);
}
