// IDC-027 platform floors: forbid policies a facility cannot change (a facility has no policy source of its own yet).
// Every id here is a contract with ClinicalReadScope's error mapping and with the tests; do not rename one without both.

// NB-041 dual verification: the PEP answers 403 verification-required.
@id("floor-staff-unverified")
forbid (principal, action, resource) when { !principal.verified };

// No such patient in the caller's tenant: the PEP answers 404 patient-not-found, the same as for a hidden one.
@id("floor-patient-missing")
forbid (principal, action, resource) when { !resource.exists };

// IDC-006 default-deny clinics: needs a data_processing grant or an emergency treatment basis.
@id("floor-consent-default-deny")
forbid (principal, action, resource)
when { resource.consentDefaultDeny && !resource.consentGranted && !resource.emergencyBasis };

// Legacy clinics: only a withdrawn data_processing consent blocks. Break-glass never lifts any consent floor.
@id("floor-consent-withdrawn")
forbid (principal, action, resource)
when { !resource.consentDefaultDeny && resource.consentWithdrawn };

// IDC-027 AC6: billing and reception roles never read clinical notes, whatever the facility configures. The PEP answers 403.
@id("floor-role-no-clinical-notes")
forbid (principal, action == Nabd::Action::"readNote", resource)
when { ["billing", "receptionist", "frontdesk_vitals"].contains(principal.role) };
