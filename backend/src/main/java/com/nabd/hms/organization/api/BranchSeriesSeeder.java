package com.nabd.hms.organization.api;

import java.util.UUID;

/**
 * PLT-025: a new branch starts with its own gapless series, prefixed with the branch code (BLR2-26-27-00001). Both calls run in the
 * caller's transaction, with the branch bound as the tenant (invoice_series is RLS-protected).
 */
public interface BranchSeriesSeeder {

    /** Seeds the invoice, credit note, receipt and debit note series; a no-op when the series already exist or no prefix fits the region's length limit. */
    void seed(UUID tenantId, String branchCode);

    /** Provisioning undo: removes the unused series of a branch that is being rolled back. */
    void remove(UUID tenantId);

    /** Binds the branch's unused series to a tax registration, locking them first; false (nothing changed) when an issued series has another registration. */
    boolean bindRegistration(UUID tenantId, UUID registrationId);
}
