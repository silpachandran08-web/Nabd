package com.nabd.hms.billing.api;

import java.util.UUID;

/** COM-045: sends a patient the OTP-protected link to their tax invoice, as a SECURE_LINK message (IDC-015). Runs in the caller's tenant transaction. */
public interface InvoiceLinks {

    /** False (and nothing sent) when the patient cannot receive a link: no phone, not active or no processing consent. */
    boolean send(UUID staffId, UUID invoiceId);
}
