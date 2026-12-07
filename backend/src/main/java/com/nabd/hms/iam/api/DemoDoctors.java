package com.nabd.hms.iam.api;

import java.util.List;
import java.util.UUID;

/** ADM-003: the demo clinicians of a trial tenant (no sign-in, no registration number). Owned here because they are staff rows. */
public interface DemoDoctors {

    /** Inserts {@code count} active demo doctors with the given role; runs in the caller's tenant transaction. */
    List<UUID> insert(UUID tenantId, UUID roleId, String specialtyLabel, int count, String emailDomain);

    /** Saga rollback: removes the demo doctors (email on {@code emailDomain}). */
    void deleteDemo(UUID tenantId, String emailDomain);
}
