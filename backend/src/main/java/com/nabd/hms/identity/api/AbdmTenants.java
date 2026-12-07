package com.nabd.hms.identity.api;

import java.util.Optional;
import java.util.UUID;

/**
 * IDC-058: which clinic owns the ABDM facility id (HIP id) of a gateway callback that carries no tenant. Exactly one enabled, HFR-verified clinic may
 * own it; none (unknown, disabled, ambiguous) is empty and the callback is dropped. A system read, outside any tenant transaction.
 */
public interface AbdmTenants {

    Optional<UUID> tenantForHip(String hipId);
}
