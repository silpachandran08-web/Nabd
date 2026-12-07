// PHL-028: supplier payables, pure helpers (unit-tested in tests/unit/auto-w13-phl028-payables.test.mjs). Money is handled in minor units
// (integers) so a split of a payment never drifts by a paisa.

export const PAY_METHODS = [
  { id: "cash", label: "Cash" },
  { id: "bank", label: "Bank transfer" },
  { id: "upi", label: "UPI" },
  { id: "cheque", label: "Cheque" },
] as const;

export type OpenBill = { receiptId: string; outstanding: number | string };

/** "12.50" -> 1250; null when it is not a positive amount with at most two decimals. */
export function toMinor(v: string): number | null {
  const s = v.trim();
  if (!/^\d+(\.\d{1,2})?$/.test(s)) return null;
  const n = Math.round(Number(s) * 100);
  return n > 0 ? n : null;
}

export const fromMinor = (n: number): string => (n / 100).toFixed(2);

/** What the supplier bill's match shows: the invoice against the receipt, with the signed difference when it is out of tolerance. */
export function matchLabel(status: string, variancePct?: number | string | null): string {
  if (status === "matched") return "Matched";
  if (status === "mismatch") {
    const p = Number(variancePct ?? 0);
    return `Mismatch ${p > 0 ? "+" : ""}${p}%`;
  }
  return "Invoice not entered";
}

/** Spreads a payment over the open bills, oldest first (bills arrive oldest first); returns receiptId -> amount text. */
export function allocateOldestFirst(amount: string, bills: OpenBill[]): Record<string, string> {
  let left = toMinor(amount) ?? 0;
  const out: Record<string, string> = {};
  for (const b of bills) {
    if (left <= 0) break;
    const take = Math.min(left, Math.round(Number(b.outstanding) * 100));
    if (take > 0) out[b.receiptId] = fromMinor(take);
    left -= take;
  }
  return out;
}

/** The first reason a payment form cannot be sent, or null. */
export function paymentProblem(amount: string, alloc: Record<string, string>, bills: OpenBill[]): string | null {
  const total = toMinor(amount);
  if (total === null) return "Enter the amount paid, with at most two decimals.";
  let sum = 0;
  for (const b of bills) {
    const raw = (alloc[b.receiptId] ?? "").trim();
    if (raw === "") continue;
    const m = toMinor(raw);
    if (m === null) return "Allocations are amounts with at most two decimals.";
    if (m > Math.round(Number(b.outstanding) * 100)) return "An allocation is more than that bill has left to pay.";
    sum += m;
  }
  return sum > total ? "The allocations add up to more than the payment." : null;
}

export const allocationBody = (alloc: Record<string, string>) =>
  Object.entries(alloc).filter(([, v]) => v.trim() !== "").map(([receiptId, v]) => ({ receiptId, amount: Number(v) }));
