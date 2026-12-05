package com.nabd.hms.patient.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-029: who counts as a patient's family for moving package sessions. A link is a guardian relation either way round
 * (patients.guardian_id) or an active caregiver link (patient_proxies, either direction); a pending or revoked one does not count.
 * Runs in the caller's tenant transaction.
 */
public interface FamilyLinks {

    @io.swagger.v3.oas.annotations.media.Schema(name = "FamilyMember")
    record Member(UUID patientId, String name, String relation) {
    }

    /** True when the two active patients of the bound tenant are linked. */
    boolean linked(UUID a, UUID b);

    /** The patient's active family links, by name. Empty for an unknown patient. */
    List<Member> members(UUID patientId);

    /** The number the holder's one-time code goes to (E.164 as stored); empty when none is on file or the patient is not active. */
    Optional<String> contactPhone(UUID patientId);
}
