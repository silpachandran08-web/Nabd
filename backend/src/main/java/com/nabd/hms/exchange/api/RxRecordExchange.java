package com.nabd.hms.exchange.api;

import java.util.UUID;

/**
 * CLN-028: a signed prescription is offered to the clinic's ABDM exchange as a PrescriptionRecord. Only queues (a row in rx_exchange_submissions):
 * the bundle is built and the care-context link sent later by the worker, outside any transaction. A prescription is queued only for a patient
 * with a linked ABHA at a clinic with ABDM switched on, a verified HFR id, granted data-processing consent and no exchange opt-out; anything else
 * adds nothing (fail closed). Idempotent: a redelivered event adds nothing. Runs in the caller's tenant transaction.
 */
public interface RxRecordExchange {

    void onSigned(UUID prescriptionId, UUID queueEntryId);

    /** What the prescriber sees on the Rx card: null when the prescription was never offered to ABHA, else queued, shared or not_shared (skipped or given up: no reason is shown). */
    String shareState(UUID prescriptionId);
}
