package com.nabd.hms.iam.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * IDC-037: the staff row's link to a Nabd Practitioner (staff.practitioner_ref; iam is the only writer of staff). Runs in the caller's
 * tenant transaction (RLS); the tenant is never a parameter.
 */
public interface StaffPractitionerRefs {

    /** @param ref the Practitioner id as text, null until linked */
    record Holder(UUID staffId, String name, String ref) {
    }

    /** A staff member not yet linked, with the numbers already on the row (V55 professional_registration_no, IDC-016 hpr_id). */
    record Unlinked(UUID staffId, String name, String professionalRegistrationNo, String hprId) {
    }

    Optional<Holder> find(UUID staffId);

    /** Links the staff member; false when she is not in the bound tenant. */
    boolean link(UUID staffId, String ref);

    /** Every staff member of the bound tenant that points at a Practitioner. */
    List<Holder> linked();

    /** Staff with no Practitioner yet that carry a registration number or a verified HPR id (the IDC-037 backfill), ordered by id. */
    List<Unlinked> unlinkedWithNumbers();
}
