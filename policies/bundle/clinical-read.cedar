// IDC-027 clinical-read policies (facility-level rules land here from IDC-029/030/031; floors are in floor.cedar).

// IDC-001 / NB-051: an own_patients_only doctor reads only patients she has an appointment or visit with.
// PLT-012: a break-glass token lifts this rule only.
@id("scope-own-patients")
forbid (principal, action, resource)
when { principal.scope == "own_patients_only" && !resource.treatedBy.contains(principal) }
unless { context.breakGlass };

// IDC-029 facility visibility (doc 07 6.1). The caller's own patients (treatedBy: she is the doctor of a visit or appointment) and an
// explicit care-team member always stay visible; PLT-012 break-glass lifts these rules only (the floors stay).
// SAME_DEPT_PLUS_REFERRED: a caller with a department is denied a patient seen only in other departments. A transfer leg puts the patient
// in her department for that encounter. A department allow cell lifts the rule.
@id("visibility-same-dept")
forbid (principal, action, resource)
when { context.visibilityMode == "SAME_DEPT_PLUS_REFERRED" && principal.hasDepartment && resource.hasEncounters
       && !resource.seenInViewerDept && !resource.treatedBy.contains(principal) && !resource.careTeam && resource.deptOverride != "allow" }
unless { context.breakGlass };

// CARE_TEAM_ONLY: only the derived care team (the treating doctor) and explicit members read.
@id("visibility-care-team-only")
forbid (principal, action, resource)
when { context.visibilityMode == "CARE_TEAM_ONLY" && !resource.treatedBy.contains(principal) && !resource.careTeam }
unless { context.breakGlass };

// A department deny cell hides the source department's patients from the viewer department, in every mode.
@id("visibility-dept-deny")
forbid (principal, action, resource)
when { resource.deptOverride == "deny" && !resource.treatedBy.contains(principal) && !resource.careTeam }
unless { context.breakGlass };

// The caller already holds clinical:view (Spring @PreAuthorize); everything not forbidden above is allowed.
@id("permit-clinical-read")
permit (principal, action, resource);
