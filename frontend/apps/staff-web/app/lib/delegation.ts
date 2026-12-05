// ADM-019: pure rules of the owner's delegation screen (the server enforces the same limits; this only shapes the form).
export type Delegation = {
  id: string; staffId: string; delegatedRoleId: string; delegatedRoleName: string; grantedBy: string;
  reason: string; startsAt: string; expiresAt: string; active: boolean; revokedAt: string | null; revokedReason: string | null;
};
export type GrantableRole = { id: string; name: string; permissions: string[]; stepUpRequired: boolean };
export type DelegationStatus = "active" | "expired" | "revoked";

export const MAX_DELEGATION_DAYS = 30;

/** Revoked wins over expired; "active" is the server's own judgement of the delegation window. */
export function delegationStatus(d: Pick<Delegation, "active" | "revokedAt" | "revokedReason">): DelegationStatus {
  if (d.revokedAt && d.revokedReason !== "expired") return "revoked";
  return d.active ? "active" : "expired";
}

/** Latest end the form offers, as a datetime-local value (a minute inside the server's 30 day ceiling). */
export function maxUntil(now: Date): string {
  return toLocalInput(new Date(now.getTime() + MAX_DELEGATION_DAYS * 86_400_000 - 60_000));
}

export function toLocalInput(d: Date): string {
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`;
}

export type DelegationForm = { staffId: string; roleId: string; until: string; reason: string };

/** Null when the form can be sent; otherwise what to tell the owner. */
export function formIssue(f: DelegationForm, now: Date): string | null {
  if (!f.staffId) return "Choose who covers for you.";
  if (!f.roleId) return "Choose what to delegate.";
  if (!f.reason.trim()) return "Give a reason.";
  const end = new Date(f.until);
  if (!f.until || Number.isNaN(end.getTime()) || end <= now) return "Choose an end time in the future.";
  if (end > new Date(now.getTime() + MAX_DELEGATION_DAYS * 86_400_000)) return "A delegation can last 30 days at most.";
  return null;
}

export const delegationBody = (f: DelegationForm) => ({
  staffId: f.staffId, delegatedRoleId: f.roleId, reason: f.reason.trim(), expiresAt: new Date(f.until).toISOString(),
});
