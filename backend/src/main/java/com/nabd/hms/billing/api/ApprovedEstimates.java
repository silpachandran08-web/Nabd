package com.nabd.hms.billing.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * CLN-051: what the dental plan needs from a FIN-030 estimate: whose it is and the descriptions of the items the patient approved.
 * Empty when the estimate does not exist or nothing is approved yet. Runs in the caller's tenant transaction.
 */
public interface ApprovedEstimates {

    record Approved(UUID patientId, List<String> itemDescriptions) {
    }

    Optional<Approved> approved(UUID tenantId, UUID estimateId);
}
