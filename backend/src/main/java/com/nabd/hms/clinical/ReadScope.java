package com.nabd.hms.clinical;

import java.util.List;
import java.util.UUID;

/**
 * IDC-001: who is reading clinical data, resolved once per request by {@link ClinicalReadScope#resolve}.
 * scopedToDoctorId is the caller's own id for an own_patients_only staff member, null otherwise (whole clinic).
 * fieldGrants: empty = no custom restriction (NB-052), otherwise only the listed field groups are returned.
 * IDC-027: role (roles.preset_code or "custom"), staffScope (staff.scope) and breakGlass are the caller facts the policy engine
 * decides on; IDC-030 breakGlassGrantId is the live grant (so a denied read is tied to it), breakGlassPatientId is the one patient the caller's live grant names (null without an active grant: fail closed); the decision itself is made by {@link ClinicalReadScope} through the PEP, never from this record.
 */
public record ReadScope(UUID tenantId, UUID staffId, UUID scopedToDoctorId, List<String> fieldGrants,
                        String role, String staffScope, boolean breakGlass, UUID breakGlassPatientId, UUID breakGlassGrantId) {

    /** No break-glass patient: every caller that is not on an emergency token. */
    public ReadScope(UUID tenantId, UUID staffId, UUID scopedToDoctorId, List<String> fieldGrants, String role, String staffScope, boolean breakGlass) {
        this(tenantId, staffId, scopedToDoctorId, fieldGrants, role, staffScope, breakGlass, null, null);
    }

    /** IDC-030: the policy's break-glass fact is true for this one patient only, and only while the grant is active and unexpired. */
    public boolean breakGlassFor(UUID patientId) {
        return breakGlassPatientId != null && breakGlassPatientId.equals(patientId);
    }

    /**
     * IDC-027: a PREFILTER for the three clinic-wide lists (conditions due, encounters, today's vaccine log) so a page is not
     * filled with rows the caller cannot see. It is not the access decision: every row it returns is checked again by
     * {@link ClinicalReadScope#permitted}, and a row the policy denies is dropped. Consent (NB-053), then own-patients (NB-051)
     * via appointments OR queue_entries, so a walk-in without an appointment stays visible to the doctor who saw her.
     * Args are SQL expressions of the enclosing query (e.g. "q.patient_id", "q.tenant_id").
     */
    public String listPrefilter(String patientIdExpr, String tenantIdExpr) {
        String consent = com.nabd.hms.patient.api.ConsentGateSql.gate(patientIdExpr, tenantIdExpr);
        if (scopedToDoctorId == null) {
            return consent;
        }
        // Inlined, not bound: a java.util.UUID's toString is hex and dashes only, so it cannot carry SQL,
        // and callers keep their own positional parameter lists untouched.
        String doctor = "'" + scopedToDoctorId + "'::uuid";
        return consent
                + "AND (EXISTS (SELECT 1 FROM appointments rs_a WHERE rs_a.tenant_id = " + tenantIdExpr
                + " AND rs_a.doctor_id = " + doctor + " AND rs_a.patient_id = " + patientIdExpr + ")"
                + " OR EXISTS (SELECT 1 FROM queue_entries rs_q WHERE rs_q.tenant_id = " + tenantIdExpr
                + " AND rs_q.doctor_id = " + doctor + " AND rs_q.patient_id = " + patientIdExpr + ")) ";
    }

    /** NB-052 field grant check: true when the caller may see this field group (e.g. "diagnosis"). */
    public boolean sees(String fieldGroup) {
        return fieldGrants == null || fieldGrants.isEmpty() || fieldGrants.contains(fieldGroup);
    }
}
