// PLT-057: what the ticket form tells staff, before they send, about how Nabd support may look into the clinic.
// The two scopes and the 60-minute ceiling mirror SupportAccessService (SCOPES, MAX_MINUTES); no patient data is involved.
export const SCOPE_KEYS = ["config_only", "redacted_patient_view"] as const;
export type ScopeKey = (typeof SCOPE_KEYS)[number];
export type AccessRequest = { id: string; scope: string; minutes: number; status: string; windowEndsAt?: string | null };

/** Requests that still matter to the people filing a ticket: waiting for the owner, or a session that is open. */
export const openRequests = (items: readonly AccessRequest[] | undefined): AccessRequest[] =>
  (items ?? []).filter((r) => r.status === "requested" || r.status === "active");

/** An unknown scope is shown as the stricter (clinic settings only) wording, never as a wider one. */
export const scopeKey = (scope: string): ScopeKey => (scope === "redacted_patient_view" ? "redacted_patient_view" : "config_only");
