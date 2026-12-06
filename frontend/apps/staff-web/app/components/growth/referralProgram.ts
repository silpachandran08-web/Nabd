// COM-059: the referral programme settings form's rules and the request built from it. Pure, no I/O. Rewards are clinic credit only (no cash type exists).
export const REWARD_TYPES = ["discount", "addon", "wallet_credit"] as const;
export type RewardType = (typeof REWARD_TYPES)[number];

export type ReferralSettings = {
  enabled: boolean; rewardType: RewardType | null; amountMinor: number | null; addonChargeCode: string | null; monthlyCap: number; expiryDays: number;
  advertisingPermitRequired: boolean; advertisingPermitAcknowledgedAt: string | null; rewardTypes: RewardType[]; currency: string; minorUnits: number;
};
export type ReferralRow = { attributionId: string; referrerName: string | null; code: string; status: "pending" | "qualified" | "rewarded" | "rejected" | "capped"; reason: string | null; createdAt: string; qualifiedAt: string | null };
export type ReferralRewardsPage = { items: ReferralRow[]; total: number };

export type Draft = { enabled: boolean; type: RewardType | ""; amount: string; addon: string; cap: string; expiry: string; permit: boolean };
export type DraftProblem = "type" | "amount" | "addon" | "cap" | "expiry" | "permit";

/** The credit the owner types is in major units (rupees, riyals); the server stores minor units. */
export const toMinor = (major: string, minorUnits: number): number | null => {
  const s = major.trim();
  if (!/^\d+(\.\d+)?$/.test(s)) return null;
  const n = Math.round(Number(s) * 10 ** minorUnits);
  return Number.isSafeInteger(n) && n > 0 ? n : null;
};
export const toMajor = (minor: number | null, minorUnits: number): string => (minor == null ? "" : (minor / 10 ** minorUnits).toFixed(minorUnits));

export const toDraft = (s: ReferralSettings): Draft => ({ enabled: s.enabled, type: s.rewardType ?? "", amount: toMajor(s.amountMinor, s.minorUnits), addon: s.addonChargeCode ?? "",
  cap: String(s.monthlyCap), expiry: String(s.expiryDays), permit: s.advertisingPermitAcknowledgedAt != null });

const whole = (s: string, lo: number, hi: number) => /^\d+$/.test(s.trim()) && +s >= lo && +s <= hi;

/** The first rule the draft breaks (same limits as the server), or null. Off needs nothing but valid ranges; on needs the reward, and KSA clinics the permit tick. */
export function draftProblem(d: Draft, s: Pick<ReferralSettings, "minorUnits" | "advertisingPermitRequired" | "advertisingPermitAcknowledgedAt">): DraftProblem | null {
  if (!whole(d.cap, 1, 50)) return "cap";
  if (!whole(d.expiry, 1, 365)) return "expiry";
  if (d.type === "" ) return d.enabled ? "type" : null;
  if (d.type === "addon") { if (d.enabled && d.addon.trim() === "") return "addon"; }
  else if (d.enabled || d.amount.trim() !== "") { if (toMinor(d.amount, s.minorUnits) == null) return "amount"; }
  if (d.enabled && s.advertisingPermitRequired && s.advertisingPermitAcknowledgedAt == null && !d.permit) return "permit";
  return null;
}

export function toRequest(d: Draft, s: Pick<ReferralSettings, "minorUnits" | "advertisingPermitRequired">) {
  const addon = d.type === "addon";
  return {
    enabled: d.enabled,
    rewardType: d.type === "" ? null : d.type,
    amountMinor: d.type === "" || addon ? null : toMinor(d.amount, s.minorUnits),
    addonChargeCode: addon && d.addon.trim() !== "" ? d.addon.trim() : null,
    monthlyCap: Number(d.cap),
    expiryDays: Number(d.expiry),
    ...(s.advertisingPermitRequired && d.permit ? { advertisingPermitAcknowledged: true } : {}),
  };
}

/** The label key (under shell.referral.status) of a row: a capped row says why. */
export const rowStatusKey = (r: Pick<ReferralRow, "status" | "reason">): string => (r.status === "capped" && r.reason === "MONTHLY_CAP_REACHED" ? "monthlyCapReached" : r.status);
