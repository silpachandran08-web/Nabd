package com.nabd.hms.exchange.api;

import java.util.List;
import java.util.UUID;

/**
 * IDC-027: the policy decision point for clinical reads, the only thing the PEP (clinical.ClinicalReadScope) calls. Pure: it
 * decides from the facts it is handed and reads nothing else, so it needs no tenant context and no database. It never throws:
 * any engine error is a deny whose ids are {@link #ERROR_ID} (fail closed), and the PEP maps that to 503.
 */
public interface ClinicalReadPolicy {

    /** The one determining id of a denial caused by an engine error, not by a policy. */
    String ERROR_ID = "pdp-error";

    /** readNote = the note body and its amendments; readPatient = every other clinical read of one patient's data. */
    enum Action {
        READ_PATIENT("readPatient"), READ_NOTE("readNote");

        public final String cedarName;

        Action(String cedarName) {
            this.cedarName = cedarName;
        }
    }

    /**
     * What the PEP knows about the caller and the patient for one read. role is roles.preset_code or "custom"; scope is
     * staff.scope; consent facts are the raw state (ConsentGateSql.facts), their meaning is decided by the policies.
     */
    record Facts(UUID staffId, String role, String scope, boolean verified, boolean breakGlass, UUID patientId, boolean patientExists,
                 boolean consentDefaultDeny, boolean consentGranted, boolean emergencyBasis, boolean consentWithdrawn, boolean treatedByStaff,
                 String visibilityMode, boolean staffHasDepartment, boolean patientHasEncounters, boolean seenInViewerDept,
                 boolean careTeamMember, String deptOverride) {

        /** IDC-029: the facility's mode, as reported by exchange.api.AccessPolicies (the department and care-team facts of this read). */
        public static final String ALL_DEPARTMENTS = "ALL_DEPARTMENTS";

        /** The facts before IDC-029: no department rule applies (mode ALL_DEPARTMENTS, no override). */
        public Facts(UUID staffId, String role, String scope, boolean verified, boolean breakGlass, UUID patientId, boolean patientExists,
                     boolean consentDefaultDeny, boolean consentGranted, boolean emergencyBasis, boolean consentWithdrawn, boolean treatedByStaff) {
            this(staffId, role, scope, verified, breakGlass, patientId, patientExists, consentDefaultDeny, consentGranted, emergencyBasis,
                    consentWithdrawn, treatedByStaff, ALL_DEPARTMENTS, false, false, false, false, "none");
        }

        /** The same facts with the IDC-029 facility facts filled in. */
        public Facts withView(String mode, boolean staffHasDepartment, boolean hasEncounters, boolean seenInViewerDept, boolean careTeam, String override) {
            return new Facts(staffId, role, scope, verified, breakGlass, patientId, patientExists, consentDefaultDeny, consentGranted, emergencyBasis,
                    consentWithdrawn, treatedByStaff, mode, staffHasDepartment, hasEncounters, seenInViewerDept, careTeam, override);
        }
    }

    /** policyIds = the policies that determined the decision (the permit that allowed it, or every forbid that applied). */
    record Decision(boolean permit, List<String> policyIds, String bundleVersion) {
        public boolean determinedBy(String policyId) {
            return policyIds.contains(policyId);
        }

        public boolean error() {
            return determinedBy(ERROR_ID);
        }
    }

    Decision decide(Action action, Facts facts);

    /** "<VERSION>+<first 12 hex of the sha-256 of the bundle text>": changes whenever a policy or the schema changes. */
    String bundleVersion();
}
