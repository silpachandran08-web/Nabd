// IDC-027 clinical-read policies (facility-level rules land here from IDC-029/030/031; floors are in floor.cedar).

// IDC-001 / NB-051: an own_patients_only doctor reads only patients she has an appointment or visit with.
// PLT-012: a break-glass token lifts this rule only.
@id("scope-own-patients")
forbid (principal, action, resource)
when { principal.scope == "own_patients_only" && !resource.treatedBy.contains(principal) }
unless { context.breakGlass };

// The caller already holds clinical:view (Spring @PreAuthorize); everything not forbidden above is allowed.
@id("permit-clinical-read")
permit (principal, action, resource);
