// FIN-013: pure rules of the refund drawer and the approvals inbox (POST /billing/invoices/{id}/refund-requests, .../approve, .../reject).
import { parseQty } from "./pharmacyReturn.ts";

export type RefundInvoice = {
  id: string; invoiceNumber: string; currency: string; status: string; total: number | string; paid: number | string;
  lineItems: { id: string; chargeName: string; quantity: number; lineTotal: number | string }[];
  payments: { id: string; method: string; amount: number | string }[];
};
export type Basis = "lines" | "amount";
export type RefundForm = { basis: Basis; picks: Record<string, string>; amount: string; reasonCode: string; note: string; needsNote: boolean; paymentId: string };
export type RefundBody = {
  lines?: { lineId: string; quantity: number }[]; amount?: number; reasonCode: string; note?: string;
  refundTo?: { paymentId: string; amount: number }[];
};
/** i18n keys under billing.refundDrawer.problem.* */
export type RefundProblem = "pickLine" | "qtyRange" | "amountInvalid" | "reasonRequired" | "noteRequired" | "paymentRoom";

/** A refund can be asked for only on an invoice that took money and is not void or already fully refunded. */
export const refundable = (inv: Pick<RefundInvoice, "status" | "paid">): boolean => Number(inv.paid) > 0 && !["void", "refunded", "cancelled"].includes(inv.status);

/** The POST body for the drawer, or the problem to show instead. A payment is chosen only for an amount refund (a line refund's total is the server's). */
export function refundBody(inv: RefundInvoice, f: RefundForm): { body: RefundBody } | { problem: RefundProblem; name?: string } {
  const body: RefundBody = { reasonCode: f.reasonCode };
  if (!f.reasonCode) return { problem: "reasonRequired" };
  if (f.needsNote && !f.note.trim()) return { problem: "noteRequired" };
  if (f.note.trim()) body.note = f.note.trim();
  if (f.basis === "lines") {
    const lines: NonNullable<RefundBody["lines"]> = [];
    for (const l of inv.lineItems) {
      const typed = f.picks[l.id];
      if (typed === undefined) continue;
      const q = parseQty(typed, l.quantity);
      if (q == null) return { problem: "qtyRange", name: l.chargeName };
      lines.push({ lineId: l.id, quantity: q });
    }
    if (lines.length === 0) return { problem: "pickLine" };
    body.lines = lines;
  } else {
    const t = f.amount.trim();
    const n = Number(t);
    if (!/^\d{1,10}(\.\d{1,3})?$/.test(t) || !(n > 0)) return { problem: "amountInvalid" };
    body.amount = n;
    if (f.paymentId) {
      const p = inv.payments.find((x) => x.id === f.paymentId);
      if (!p || n > Number(p.amount)) return { problem: "paymentRoom" };
      body.refundTo = [{ paymentId: f.paymentId, amount: n }];
    }
  }
  return { body };
}

/** i18n key under billing.refundDrawer.error.* for a refused request or decision (server problem `code`), else null. */
export function refundErrorKey(problem: unknown): string | null {
  const p = (problem && typeof problem === "object" ? problem : {}) as { code?: unknown };
  const map: Record<string, string> = {
    OPEN_REQUEST_EXISTS: "open", EXCEEDS_REFUNDABLE: "exceeds", REFUND_TO_MISMATCH: "mismatch", SAME_USER: "sameUser",
    THRESHOLD_REQUIRES_OWNER: "threshold", AMOUNT_CHANGED: "changed", ALREADY_DECIDED: "decided",
  };
  return typeof p.code === "string" ? map[p.code] ?? null : null;
}
