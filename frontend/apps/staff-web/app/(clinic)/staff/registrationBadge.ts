// IDC-037: the Staff & Access badge for a doctor's council registrations, from GET /v1/identity/staff-registrations. A verified registration
// is verified once for every facility; the server already turns a lapsed one into "expired" on the clinic's own date.
export type Registration = { id: string; registry: string; validUntil?: string | null; state: "verified" | "expired" | "pending" | "rejected" };
export type StaffRegistrations = { staffId: string; practitionerId: string; registrations: Registration[] };
export type RegistrationBadge = { label: string; tone: "ok" | "warn" | "danger" };

const REGISTRY_NAMES: Record<string, string> = { HPR: "HPR", NMC: "NMC", STATE_MC: "State council", DHA: "DHA", DOH_AD: "DOH Abu Dhabi", MOHAP: "MOHAP", SCFHS: "SCFHS", QCHP: "QCHP" };
const name = (r: string) => REGISTRY_NAMES[r] ?? r;

/** Null when the staff member has no registration to show (no badge at all). Verified beats expired beats pending. */
export function registrationBadge(rows: Registration[] | undefined): RegistrationBadge | null {
  const live = (rows ?? []).filter((r) => r.state !== "rejected");
  const pick = (state: Registration["state"]) => live.filter((r) => r.state === state).sort((a, b) => (b.validUntil ?? "9999").localeCompare(a.validUntil ?? "9999"))[0];
  const verified = pick("verified");
  if (verified) return { label: `Verified · ${name(verified.registry)}${verified.validUntil ? ` · until ${verified.validUntil}` : ""}`, tone: "ok" };
  const expired = pick("expired");
  if (expired) return { label: `Expired · ${name(expired.registry)}${expired.validUntil ? ` · ${expired.validUntil}` : ""}`, tone: "danger" };
  const pending = pick("pending");
  if (pending) return { label: `Registration under review · ${name(pending.registry)}`, tone: "warn" };
  return null;
}
