// PHL-014: pure rules of the one-action dispense overlay (no React, so node:test covers them).

export type DispenseBatch = { batchId: string; batchNo: string | null; expiryDate: string; qty: number };
/** One line of GET /pharmacy/dispenses/proposal. itemId null = no price-list item matched the drug ("choose item"). */
export type ProposalLine = {
  prescriptionItemId: string; drugName: string | null; sig: string | null; itemId: string | null; itemName: string | null; chargeCode: string | null;
  prescribedQty: number | null; remainingQty: number; proposedQty: number | null; packSize: number | null; unitPrice: number | null;
  taxRatePercent: number | null; inStock: boolean; batches: DispenseBatch[];
};
export type Proposal = { worklistEntryId: string; prescriptionId: string; patientName: string | null; status: string; lines: ProposalLine[] };

/** A proposal line plus what the pharmacist changed on it. */
export type Row = ProposalLine & { qty: number; skip: boolean; reason: string };
export type RowState = "choose" | "skipped" | "nothing-left" | "out-of-stock" | "ready";

export const rowsFrom = (lines: readonly ProposalLine[]): Row[] => lines.map((l) => ({ ...l, qty: l.proposedQty ?? 0, skip: false, reason: "" }));

export function rowState(r: Row): RowState {
  if (r.skip) return "skipped";
  if (r.remainingQty <= 0) return "nothing-left"; // already dispensed in full: not on this bill
  if (!r.itemId) return "choose";
  return r.inStock && r.qty > 0 ? "ready" : "out-of-stock";
}

/** A line the pharmacist still has to resolve before billing: no item chosen, or a "not dispensed" mark without a reason. */
export const unresolved = (r: Row) => rowState(r) === "choose" || (r.skip && !r.reason.trim());

/** Dispense & bill is on when at least one line is billed and nothing is left unresolved. Out-of-stock lines must be marked not dispensed. */
export function canDispense(rows: readonly Row[]): boolean {
  return rows.some((r) => rowState(r) === "ready") && rows.every((r) => ["ready", "nothing-left"].includes(rowState(r)) || (r.skip && !!r.reason.trim()));
}

/** The lines the server prices (POST /billing/quotes). */
export const quoteLines = (rows: readonly Row[]) => rows.filter((r) => rowState(r) === "ready" && r.chargeCode).map((r) => ({ chargeCode: r.chargeCode as string, quantity: r.qty }));

/** POST /pharmacy/dispenses body. Lines already dispensed in full are left out; a skipped line carries its reason. */
type BodyLine = { prescriptionItemId: string; itemId?: string | null; qty?: number; notDispensedReason?: string };
export function dispenseBody(entryId: string, rows: readonly Row[], cashMinor?: number) {
  const lines = rows.flatMap((r): BodyLine[] => {
    const s = rowState(r);
    if (s === "skipped") return [{ prescriptionItemId: r.prescriptionItemId, notDispensedReason: r.reason.trim() }];
    return s === "ready" ? [{ prescriptionItemId: r.prescriptionItemId, itemId: r.itemId, qty: r.qty }] : [];
  });
  return { worklistEntryId: entryId, lines, ...(cashMinor ? { payments: [{ method: "cash", amount: cashMinor / 100 }] } : {}) };
}

/** "B123 · exp 03/2027 ×5": the FEFO chip of one batch. */
export function batchChip(b: DispenseBatch): string {
  const [y, m] = b.expiryDate.split("-");
  return `${b.batchNo ?? "batch"} · exp ${m}/${y} ×${b.qty}`;
}
