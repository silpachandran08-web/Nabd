package com.nabd.hms.specialty.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** CLN-046: what the clinical module needs from the chronic registers. Runs in the caller's transaction and bound tenant. */
public interface RegisterLink {

    /** The patient's register targets (see {@link RegisterTargets}), merged over their active enrolments; empty when they are in no register or none is configured. */
    Map<String, Object> targetsFor(UUID tenantId, UUID patientId);

    /** {@link #targetsFor} for many patients in one query; a patient with no targets is absent. */
    Map<UUID, Map<String, Object>> targetsFor(UUID tenantId, Collection<UUID> patientIds);

    /** A visit's vitals were stored: an enrolled patient's next review date moves to today plus the register's interval (when one is configured). */
    void vitalsRecorded(UUID tenantId, UUID patientId);

    /** A coded diagnosis was saved: the patient joins every register whose ICD-10 ranges match, when the register auto-enrols and the plan includes it. */
    void diagnosisRecorded(UUID tenantId, UUID patientId, String icd10Code, UUID staffId);

    /** @throws com.nabd.hms.common.ApiException 422 UNIT_NOT_ALLOWED for mmol/L on an India tenant. */
    void requireGlucoseUnit(UUID tenantId, String unit);
}
