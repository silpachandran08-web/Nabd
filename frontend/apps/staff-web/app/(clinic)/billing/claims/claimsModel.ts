import { formatMoney, minorDigits } from "@nabd/i18n";

// FIN-038: pure rules of the claims board (kept out of the components so they are unit-tested). The shapes mirror
// /v1/insurance/claims (ClaimController); they are typed here until the generated client is regenerated after the merge.
export type ClaimSummary = {
  claimId: string; invoiceId: string; patientId: string; preauthId: string | null; payerId: string; payerName: string; status: string;
  externalRef: string | null; currency: string; claimedMinor: number; approvedMinor: number | null; paidMinor: number; deductedMinor: number;
  outstandingMinor: number; submittedAt: string | null; settledAt: string | null; failureReason: string | null;
};
export type ClaimDeduction = { id: string; amountMinor: number; reasonCode: string; reason: string | null; decision: string; createdAt: string };
export type ClaimEvent = { id: string; kind: string; fromStatus: string | null; toStatus: string | null; message: string | null; createdAt: string };
export type ClaimDetail = { patientId: string; claim: ClaimSummary; deductions: ClaimDeduction[]; events: ClaimEvent[]; replayed: boolean };
export type ClaimPage = { items: ClaimSummary[]; nextCursor: string | null };
export type Buckets = { days0to30Minor: number; days31to60Minor: number; days61to90Minor: number; daysOver90Minor: number; totalMinor: number };
export type PayerReceivable = { payerId: string; payerName: string; currency: string; claimCount: number; buckets: Buckets };
export type Receivables = { asOf: string; items: PayerReceivable[] };

export const BOARD_FILTERS = ["", "submitted", "under_review", "queried", "approved", "partially_paid", "settled", "rejected", "scrub_failed"] as const;

/** Statuses an insurer remittance, rejection or status sync can still change (the server enforces the same set). */
const OPEN = new Set(["submitted", "under_review", "queried", "approved", "partially_paid", "resubmitted"]);
export const isOpen = (status: string): boolean => OPEN.has(status);
export const isQueried = (status: string): boolean => status === "queried";
/** A claim the partner refused can be sent again. */
export const canResend = (status: string): boolean => status === "scrub_failed" || status === "draft";

/** 80000 minor of INR = "₹800.00": the exponent comes from the currency (@nabd/i18n), never a literal 2. */
export function formatMinor(minor: number, currency: string): string {
  return formatMoney(minor, currency, { minor: true });
}

/** "750", "750.5", "750.50" to minor units; null for anything else (negative, too many decimals, letters). */
export function toMinor(text: string, currency: string): number | null {
  const d = minorDigits(currency);
  const m = /^(\d{1,12})(?:\.(\d+))?$/.exec(text.trim());
  if (!m || (m[2] ?? "").length > d) return null;
  return Number(m[1]) * 10 ** d + Number((m[2] ?? "").padEnd(d, "0") || 0);
}

export type SettlementForm = { ref: string; paid: string; deduction: string; reasonCode: string; reason: string };
export type SettlementProblem = "ref" | "amount" | "empty" | "reasonCode" | "exceeds";

/**
 * The request for POST /claims/{id}/settlements, or the first problem the desk must fix. left = what the claim still has unpaid
 * and undeducted; the server stays the authority (it also refuses more than the payer owes on the invoice).
 */
export function buildSettlement(f: SettlementForm, currency: string, leftMinor: number):
  { body: { settlementRef: string; paidMinor: number; deductions: { amountMinor: number; reasonCode: string; reason?: string }[] } } | { problem: SettlementProblem } {
  if (!f.ref.trim()) return { problem: "ref" };
  const paid = f.paid.trim() === "" ? 0 : toMinor(f.paid, currency);
  const ded = f.deduction.trim() === "" ? 0 : toMinor(f.deduction, currency);
  if (paid === null || ded === null) return { problem: "amount" };
  if (paid + ded === 0) return { problem: "empty" };
  if (ded > 0 && !f.reasonCode.trim()) return { problem: "reasonCode" };
  if (paid + ded > leftMinor) return { problem: "exceeds" };
  const deductions = ded > 0 ? [{ amountMinor: ded, reasonCode: f.reasonCode.trim(), ...(f.reason.trim() ? { reason: f.reason.trim() } : {}) }] : [];
  return { body: { settlementRef: f.ref.trim(), paidMinor: paid, deductions } };
}

export const leftOf = (c: Pick<ClaimSummary, "claimedMinor" | "paidMinor" | "deductedMinor">): number => c.claimedMinor - c.paidMinor - c.deductedMinor;

/** A deduction still waiting for the desk's decision (bill the patient / write off / appeal: FIN-044). */
export const pendingDeductions = (d: ClaimDeduction[]): ClaimDeduction[] => d.filter((x) => x.decision === "pending");

export function nextPageQuery(status: string, cursor: string | null): string {
  const p = new URLSearchParams();
  if (status) p.set("status", status);
  if (cursor) p.set("cursor", cursor);
  const s = p.toString();
  return s ? `?${s}` : "";
}
