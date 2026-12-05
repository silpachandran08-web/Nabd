package com.nabd.hms.packages.api;

import java.util.List;
import java.util.UUID;

/**
 * CLN-051: how a staged plan gets bookable package items. A plan package carries no price or invoice of its own (the estimate is
 * billed at checkout); redeeming an item goes through billing.api.PackageRedemption. Runs in the caller's tenant transaction.
 */
public interface PlanPackages {

    record Created(UUID instanceId, List<UUID> itemIds) {
    }

    /** A package for the patient with one bookable item (one session) per name, in the order given. Not on sale. */
    Created createBookable(UUID tenantId, UUID staffId, UUID patientId, String packageName, List<String> itemNames);

    /** The patient's own package's session items in order (name, id); 404 for another patient's or an unknown package. */
    List<UUID> itemIds(UUID tenantId, UUID patientId, UUID instanceId);
}
