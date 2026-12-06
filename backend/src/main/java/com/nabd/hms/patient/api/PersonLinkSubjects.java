package com.nabd.hms.patient.api;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * IDC-033: what the identity module needs of a patient to link her to a Nabd Person, and the one column it may set
 * (patients.person_ref, the clinic's pairwise reference). A system read: the calling flow authorises and audits. Runs in the
 * caller's tenant transaction.
 */
public interface PersonLinkSubjects {

    /** The patient's own registered number is where the link code goes; it is never returned to a client. */
    record Subject(UUID id, String name, String phone, LocalDate dob, String personRef) {
    }

    /** Active patient of the bound tenant; empty when absent or merged away. */
    Optional<Subject> find(UUID patientId);

    /** The patient behind a clinic's pairwise reference, empty when none (the reference is tenant-scoped). */
    Optional<UUID> findByPersonRef(String personRef);

    void setPersonRef(UUID patientId, String personRef);

    /** The bound clinic's display name (the only facility metadata a Person's other clinics may see). */
    String facilityName();
}
