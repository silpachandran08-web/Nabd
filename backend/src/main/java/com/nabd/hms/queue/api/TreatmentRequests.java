package com.nabd.hms.queue.api;

import java.util.UUID;

/**
 * FIN-030: an approved estimate item becomes one open treatment request for the desk to book. Runs in the caller's tenant
 * transaction; asking twice for the same estimate item returns the same id.
 */
public interface TreatmentRequests {

    UUID open(UUID patientId, UUID estimateItemId, String chargeCode);
}
