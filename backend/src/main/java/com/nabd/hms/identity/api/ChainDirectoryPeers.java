package com.nabd.hms.identity.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * IDC-054: which clinic records of a Person match a chain-directory search, answered from the identity plane. Equality on keyed hashes
 * inside one region (a mobile, or a date of birth plus the exact name once unsealed); a Person who opted out is never returned. The
 * result only names records: whether the clinic is a sibling and what may be shown is decided by the tenant plane (exchange). Runs in
 * the caller's tenant transaction. Never log the arguments.
 */
public interface ChainDirectoryPeers {

    /** {@code personRef} is the pairwise reference of the Person at the CALLING clinic, never the sibling's. */
    record Peer(UUID personId, String personRef, UUID tenantId, UUID patientId) {
    }

    /** Records of Persons on this mobile (digits only). */
    List<Peer> byMobile(String region, String mobileDigits);

    /** Records of Persons with this date of birth and the same name (case and spacing ignored). */
    List<Peer> byNameAndDob(String region, String name, LocalDate dob);

    /** The patient's own choice (Edge, authenticated patient). False when the patient is not linked to a Person yet. */
    boolean setOptOut(String patientRef, boolean optOut);
}
