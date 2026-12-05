package com.nabd.hms.clinical.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-050: pharmacy stock the dental chair may record against ('LA given'). Implemented by pharmacy so clinical never reads stock tables. Stock data, no patient data. */
public interface UsableLots {

    record Lot(UUID itemId, String itemName, String batchNo, LocalDate expiryDate) {
    }

    /** Active, in-stock, in-date lots of the caller's pharmacy items whose name contains {@code query}, earliest expiry first. */
    List<Lot> search(UUID tenantId, LocalDate today, String query, int limit);

    Optional<Lot> find(UUID tenantId, LocalDate today, UUID itemId, String batchNo);
}
