// PHL-027: pure rules of the "Receive delivery" grid (unit-tested): pre-fill from the PO, what blocks posting, the request body, rate warnings.
// Money in major units with 2 decimals; comparisons are done in minor units so float drift cannot flag or hide a variance.

type Can = (p: "pharmacy:purchase") => boolean;
export type PoForReceipt = { status?: string; lines?: { id?: string; itemName?: string; qty?: number; receivedQty?: number; rate?: number }[] };

/** Goods can be received against a sent (or partly received) PO by someone who can purchase. Absent otherwise; the server enforces the same. */
export const canReceive = (po: PoForReceipt, can: Can): boolean =>
  can("pharmacy:purchase") && (po.status === "sent" || po.status === "partially_received") && (po.lines ?? []).some((l) => (l.qty ?? 0) > (l.receivedQty ?? 0));

export type ReceiveRow = {
  poLineId: string; itemName: string; ordered: number; poRate: number;
  batchNo: string; expiryDate: string; mrp: string; rate: string; qty: string; freeQty: string; damagedQty: string;
};

/** One row per open PO line: quantity = what is still open, rate = the PO rate, the pharmacist adds batch, expiry and MRP. */
export function receiveRows(po: PoForReceipt): ReceiveRow[] {
  return (po.lines ?? []).filter((l) => l.id && (l.qty ?? 0) > (l.receivedQty ?? 0)).map((l) => ({
    poLineId: l.id as string, itemName: l.itemName ?? "", ordered: l.qty ?? 0, poRate: l.rate ?? 0,
    batchNo: "", expiryDate: "", mrp: "", rate: (l.rate ?? 0).toFixed(2), qty: String((l.qty ?? 0) - (l.receivedQty ?? 0)), freeQty: "", damagedQty: "",
  }));
}

const minor = (v: string | number): number => Math.round(Number(v) * 100);
const whole = (v: string): boolean => /^\d{1,7}$/.test(v.trim());
const money = (v: string): boolean => /^\d{1,10}(\.\d{1,2})?$/.test(v.trim());
/** A row is part of the delivery when its received quantity is above 0 (a short line is left at 0). */
export const isReceived = (r: ReceiveRow): boolean => r.qty.trim() !== "" && Number(r.qty) > 0;

/** Rate above the PO rate: the line shows a warning. */
export const rateWarning = (r: Pick<ReceiveRow, "rate" | "poRate">): boolean => money(r.rate) && minor(r.rate) > minor(r.poRate);
/** Percent above (+) or below (-) the PO rate, 1 decimal; null when the PO rate is 0 or the rate is not a number. */
export function variancePct(r: Pick<ReceiveRow, "rate" | "poRate">): number | null {
  if (!money(r.rate) || minor(r.poRate) <= 0) return null;
  return Math.round(((minor(r.rate) - minor(r.poRate)) * 1000) / minor(r.poRate)) / 10;
}

/** What stops the delivery being posted, or null. `today` is the clinic's date as YYYY-MM-DD. */
export function receiveProblem(billNumber: string, billDate: string, rows: ReceiveRow[], today: string): string | null {
  if (!billNumber.trim()) return "Enter the supplier's bill number.";
  if (!billDate) return "Enter the bill date.";
  const got = rows.filter(isReceived);
  if (got.length === 0) return "Nothing to receive. Enter a quantity on at least one line.";
  for (const r of got) {
    const who = r.itemName || "A line";
    if (!whole(r.qty)) return `${who}: quantity must be a whole number.`;
    if (!r.batchNo.trim()) return `${who}: enter the batch number.`;
    if (!r.expiryDate) return `${who}: enter the expiry date.`;
    if (r.expiryDate < today) return `${who}: the batch is already expired and cannot be received.`;
    if (!money(r.mrp) || !money(r.rate)) return `${who}: enter MRP and rate (up to 2 decimals).`;
    if (r.freeQty.trim() && !whole(r.freeQty)) return `${who}: free quantity must be a whole number.`;
    if (r.damagedQty.trim() && !whole(r.damagedQty)) return `${who}: damaged quantity must be a whole number.`;
    if (Number(r.damagedQty || 0) > Number(r.qty)) return `${who}: damaged quantity is more than was delivered.`;
    if (Number(r.qty) > r.ordered) return `${who}: more than the ${r.ordered} ordered.`;
  }
  return null;
}

/** The POST /pharmacy/purchase-orders/{id}/receipts body: received lines only. */
export function receiveBody(billNumber: string, billDate: string, rows: ReceiveRow[]) {
  return {
    billNumber: billNumber.trim(), billDate,
    lines: rows.filter(isReceived).map((r) => ({
      poLineId: r.poLineId, batchNo: r.batchNo.trim(), expiryDate: r.expiryDate, mrp: Number(r.mrp), rate: Number(r.rate), qty: Number(r.qty),
      ...(r.freeQty.trim() ? { freeQty: Number(r.freeQty) } : {}), ...(r.damagedQty.trim() ? { damagedQty: Number(r.damagedQty) } : {}),
    })),
  };
}

/** Plain-language reason for a refused post. */
export function receiveFailure(type: string | undefined, detail: string | undefined): string {
  const t = type ?? "";
  const is = (slug: string) => t === slug || t.endsWith(`/${slug}`);
  if (is("duplicate-supplier-bill")) return "This supplier bill number was already posted.";
  if (is("batch-expired")) return detail || "A batch is already expired. Nothing was posted.";
  if (is("po-cancelled")) return "This purchase order was cancelled. Nothing can be received against it.";
  if (is("po-over-receipt")) return "A line receives more than is still open on the purchase order. Nothing was posted.";
  return detail || "Couldn't post the delivery. Nothing was posted.";
}

/** Summary shown after a post. */
export function receiveOutcome(r: { poStatus?: string; balancesWaiting?: number; lines?: { rateWarning?: boolean; damagedQty?: number }[] }): string {
  const lines = r.lines ?? [];
  const damaged = lines.reduce((n, l) => n + (l.damagedQty ?? 0), 0);
  const warned = lines.filter((l) => l.rateWarning).length;
  return [
    r.poStatus === "received" ? "Delivery posted. The purchase order is fully received." : "Delivery posted. The purchase order is still open for the rest.",
    damaged > 0 ? `${damaged} damaged unit${damaged === 1 ? "" : "s"} moved to quarantine.` : "",
    warned > 0 ? `${warned} line${warned === 1 ? "" : "s"} above the PO rate.` : "",
    (r.balancesWaiting ?? 0) > 0 ? `${r.balancesWaiting} patient${r.balancesWaiting === 1 ? " is" : "s are"} waiting for a balance of these items.` : "",
  ].filter(Boolean).join(" ");
}
