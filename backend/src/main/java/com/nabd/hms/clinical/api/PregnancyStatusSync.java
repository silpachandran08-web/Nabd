package com.nabd.hms.clinical.api;

import java.time.LocalDate;
import java.util.UUID;

/**
 * CLN-056: the one way another module sets the patient's pregnancy / lactation status (the Rx safety rules read it). The clinical module is
 * the single writer: it upserts patient_pregnancy_status, appends the history event and audits, exactly as when a doctor records the status by
 * hand. Runs in the caller's tenant transaction.
 */
public interface PregnancyStatusSync {

    /** @param status pregnant | lactating | not_pregnant; {@code expectedDeliveryDate} only with pregnant */
    void set(UUID tenantId, UUID patientId, UUID staffId, String ip, String status, LocalDate expectedDeliveryDate);
}
