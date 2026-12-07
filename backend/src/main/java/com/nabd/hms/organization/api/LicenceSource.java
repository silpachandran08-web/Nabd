package com.nabd.hms.organization.api;

/**
 * IDC-037: a module that learns of licences outside the clinic's own register (identity: council registrations verified once for every
 * facility) writes them into it before each lifecycle pass of the bound tenant. Runs in the caller's tenant transaction; must be idempotent.
 */
public interface LicenceSource {

    void sync();
}
