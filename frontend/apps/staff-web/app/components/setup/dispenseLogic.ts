// PHL-014: pure rules of the one-action dispense overlay (no React, so node:test covers them).

export type DispenseBatch = { batchId: string; batchNo: string | null; expiryDate: string; qty: number; warning?: string | null };
/** One line of GET /pharmacy/dispenses/proposal. itemId null = no price-list item matched the drug ("choose item"). */
export type ProposalLine = {
  prescriptionItemId: string; drugName: string | null; sig: string | null; itemId: string | null; itemName: string | null; chargeCode: string | null;
  prescribedQty: number | null; remainingQty: number; proposedQty: number | null; packSize: number | null; unitPrice: number | null;
  taxRatePercent: number | null; inStock: boolean; batches: DispenseBatch[];
  /** PHL-016: the prescriber forbade substitution of this line / stocked equivalents offered for a short line (empty when none or forbidden). */
  noSubstitution?: boolean; substitutes?: Equivalent[];
};
/** PHL-016: a stocked item with the same ingredients, strength and form as the prescribed product. */
export type Equivalent = { itemId: string; chargeCode: string; name: string; onHand: number; price: number | null };
export type Proposal = { worklistEntryId: string; prescriptionId: string; patientName: string | null; status: string; lines: ProposalLine[] };

/** A proposal line plus what the pharmacist changed on it. */
export type Row = ProposalLine & {
  qty: number; skip: boolean; reason: string; pick: { batchId: string; label: string; reason: string } | null;
  /** PHL-016: set when the pharmacist swapped in an equivalent; the patient's consent tick and the reason are mandatory. */
  sub: { consent: boolean; reason: string } | null;
};
export type RowState = "choose" | "skipped" | "nothing-left" | "out-of-stock" | "ready";

export const rowsFrom = (lines: readonly ProposalLine[]): Row[] => lines.map((l) => ({ ...l, qty: l.proposedQty ?? 0, skip: false, reason: "", pick: null, sub: null }));

export function rowState(r: Row): RowState {
  if (r.skip) return "skipped";
  if (r.remainingQty <= 0) return "nothing-left"; // already dispensed in full: not on this bill
  if (!r.itemId) return "choose";
  return r.inStock && r.qty > 0 ? "ready" : "out-of-stock";
}

/** A line the pharmacist still has to resolve before billing: no item chosen, or a "not dispensed" mark without a reason. */
export const unresolved = (r: Row) => rowState(r) === "choose" || (r.skip && !r.reason.trim()) || (rowState(r) === "ready" && !!r.pick && !r.pick.reason.trim()) || substitutionIncomplete(r);

/** PHL-016: a substituted line needs the consent tick and a reason before it can be billed. */
export const substitutionIncomplete = (r: Row) => !!r.sub && rowState(r) === "ready" && (!r.sub.consent || !r.sub.reason.trim());

/** Dispense & bill is on when at least one line is billed and nothing is left unresolved. Out-of-stock lines must be marked not dispensed. */
export function canDispense(rows: readonly Row[]): boolean {
  return rows.some((r) => rowState(r) === "ready") && rows.every((r) => (["ready", "nothing-left"].includes(rowState(r)) && !unresolved(r)) || (r.skip && !!r.reason.trim()));
}

/** The lines the server prices (POST /billing/quotes). */
export const quoteLines = (rows: readonly Row[]) => rows.filter((r) => rowState(r) === "ready" && r.chargeCode).map((r) => ({ chargeCode: r.chargeCode as string, quantity: r.qty }));

/** POST /pharmacy/dispenses body. Lines already dispensed in full are left out; a skipped line carries its reason. */
type BodyLine = { prescriptionItemId: string; itemId?: string | null; qty?: number; notDispensedReason?: string; batchPicks?: { batchId: string; qty: number }[]; fefoOverrideReason?: string; substitution?: { consent: true; reason: string } };
export function dispenseBody(entryId: string, rows: readonly Row[], cashMinor?: number) {
  const lines = rows.flatMap((r): BodyLine[] => {
    const s = rowState(r);
    if (s === "skipped") return [{ prescriptionItemId: r.prescriptionItemId, notDispensedReason: r.reason.trim() }];
    if (s !== "ready") return [];
    // PHL-006: a batch chosen by hand goes with its reason; otherwise the server picks first-expiry-first-out
    return [{ prescriptionItemId: r.prescriptionItemId, itemId: r.itemId, qty: r.qty, ...(r.pick ? { batchPicks: [{ batchId: r.pick.batchId, qty: r.qty }], fefoOverrideReason: r.pick.reason.trim() } : {}), ...(r.sub ? { substitution: { consent: true as const, reason: r.sub.reason.trim() } } : {}) }];
  });
  return { worklistEntryId: entryId, lines, ...(cashMinor ? { payments: [{ method: "cash", amount: cashMinor / 100 }] } : {}) };
}

/** "B123 · exp 03/2027 ×5": the FEFO chip of one batch. */
export function batchChip(b: DispenseBatch): string {
  const [y, m] = b.expiryDate.split("-");
  return `${b.batchNo ?? "batch"} · exp ${m}/${y} ×${b.qty}`;
}

/** One batch of GET /pharmacy/items/{id}/batches as the "change batch" list needs it. */
export type ShelfBatch = { batchId: string; batchNo: string | null; expiryDate: string | null; qtyOnHand: number; status: string };

/** A batch can be chosen by hand when it is active, in date (a batch is sellable through its expiry date) and holds the line quantity. */
export function pickable(b: ShelfBatch, today: string, qty: number): boolean {
  return b.status === "active" && b.qtyOnHand >= qty && (!b.expiryDate || b.expiryDate >= today);
}

/** Expired batches are shown locked (greyed), never selectable. */
export const batchExpired = (b: ShelfBatch, today: string) => !!b.expiryDate && b.expiryDate < today;
