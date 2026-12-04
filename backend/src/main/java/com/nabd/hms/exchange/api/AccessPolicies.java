package com.nabd.hms.exchange.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-029: the facility access policy (visibility mode, department cells, care team) as facts for one clinical read. The PEP
 * (clinical.ClinicalReadScope) asks for them and hands them to the {@link ClinicalReadPolicy}; this decides nothing.
 * The caller's tenant is already bound; the policy is read on every call, so a change applies on the next request (no cache).
 */
public interface AccessPolicies {

    /** deptOverride is "allow", "deny" or "none". */
    record ViewFacts(String visibilityMode, boolean staffHasDepartment, boolean patientHasEncounters, boolean seenInViewerDept,
                     boolean careTeamMember, String deptOverride) {
    }

    /** encounterId = the first leg of one encounter (queue_entries.encounter_id) to scope the read to it, or null for any encounter of the patient. */
    Map<UUID, ViewFacts> viewFacts(UUID tenantId, UUID staffId, Collection<UUID> patientIds, UUID encounterId);
}
