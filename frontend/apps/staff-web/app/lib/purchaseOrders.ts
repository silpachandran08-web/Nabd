// PHL-026: pure rules of the purchase-order screens (unit-tested): who sees which action, the draft body, totals, send outcome text.
// Money: rates are major units with 2 decimals; totals are summed in minor units so float drift cannot reach the screen.

export type PoStatus = "draft" | "approved" | "sent" | "partially_received" | "received" | "cancelled";
export const PO_STATUS_FILTERS: { id: "" | PoStatus; label: string }[] = [
  { id: "", label: "All" }, { id: "draft", label: "Draft" }, { id: "approved", label: "Approved" }, { id: "sent", label: "Sent" },
  { id: "partially_received", label: "Partly received" }, { id: "received", label: "Received" }, { id: "cancelled", label: "Cancelled" },
];
export const poStatusLabel = (s: string | undefined): string => PO_STATUS_FILTERS.find((f) => f.id === s)?.label ?? s ?? "";

type Can = (p: "pharmacy:purchase" | "pharmacy:approve") => boolean;
export type PoLike = { status?: string; requiresApproval?: boolean; approvedBy?: string | null; createdBy?: string | null; lines?: { qty?: number; receivedQty?: number }[] };

/** Approve is for a different person than the maker, with pharmacy:approve, on a draft that needs it. Absent otherwise (the server enforces the same). */
export const canApprove = (po: PoLike, staffId: string | null, can: Can): boolean =>
  can("pharmacy:approve") && po.status === "draft" && !!po.requiresApproval && !po.approvedBy && !!staffId && po.createdBy !== staffId;

/** Waiting for an approver: sending would be refused (409 approval-required), so the screen says so instead of offering Send. */
export const awaitsApproval = (po: PoLike): boolean => po.status === "draft" && !!po.requiresApproval && !po.approvedBy;

export const canSend = (po: PoLike, can: Can): boolean => can("pharmacy:purchase") && (po.status === "draft" || po.status === "approved") && !awaitsApproval(po);

export const receivedTotal = (po: PoLike): number => (po.lines ?? []).reduce((n, l) => n + (l.receivedQty ?? 0), 0);

/** Cancel until goods arrive (the server answers 409 po-already-received after that). */
export const canCancel = (po: PoLike, can: Can): boolean =>
  can("pharmacy:purchase") && (po.status === "draft" || po.status === "approved" || po.status === "sent") && receivedTotal(po) === 0;

export const receivedText = (l: { qty?: number; receivedQty?: number }): string => `${l.receivedQty ?? 0} of ${l.qty ?? 0}`;

export type DraftRow = { itemId: string; qty: string; rate: string };
export const EMPTY_ROW: DraftRow = { itemId: "", qty: "", rate: "" };
const isBlankRow = (r: DraftRow) => r.itemId === "" && r.qty.trim() === "" && r.rate.trim() === "";

/** "" is allowed (the server fills the rate); else up to 2 decimals. */
export const rateProblem = (raw: string): string | null => (raw.trim() === "" || /^\d{1,10}(\.\d{1,2})?$/.test(raw.trim()) ? null : "Rate has up to 2 decimals");
export const qtyProblem = (raw: string): string | null => (/^[1-9]\d{0,6}$/.test(raw.trim()) ? null : "Whole number, 1 or more");

/** What stops a draft being saved, or null. */
export function draftProblem(supplierId: string, rows: DraftRow[]): string | null {
  const filled = rows.filter((r) => !isBlankRow(r));
  if (!supplierId) return "Pick a supplier.";
  if (filled.length === 0) return "Add at least one item.";
  const seen = new Set<string>();
  for (const r of filled) {
    if (!r.itemId) return "Pick an item on every line.";
    if (seen.has(r.itemId)) return "An item appears twice. Merge the quantities.";
    seen.add(r.itemId);
    if (qtyProblem(r.qty) || rateProblem(r.rate)) return "Check the quantity and rate on each line.";
  }
  return null;
}

/** The POST /pharmacy/purchase-orders body: one supplier, filled lines only, a blank rate left out. */
export function draftBody(supplierId: string, rows: DraftRow[], note: string) {
  return {
    lines: rows.filter((r) => !isBlankRow(r)).map((r) => ({ supplierId, itemId: r.itemId, qty: Number(r.qty), ...(r.rate.trim() ? { rate: Number(r.rate) } : {}) })),
    ...(note.trim() ? { note: note.trim() } : {}),
  };
}

/** Sum of qty x rate in minor units; a line with no qty or no rate counts 0. */
export function totalMinor(lines: { qty?: number | string; rate?: number | string | null }[]): number {
  return lines.reduce((n, l) => {
    const q = Number(l.qty), r = Number(l.rate);
    return n + (l.rate !== "" && l.rate != null && Number.isFinite(q) && Number.isFinite(r) ? Math.round(r * 100) * q : 0);
  }, 0);
}

/** Currency of the clinic's region (a PO carries none). */
export const poCurrency = (region: string | null | undefined): string => (region === "SA" || region === "KSA" ? "SAR" : region === "AE" ? "AED" : region === "QA" ? "QAR" : "INR");

/** "" = never ask for approval; otherwise a non-negative amount with up to 2 decimals. */
export function parseThreshold(raw: string): { ok: true; value: number | null } | { ok: false } {
  const v = raw.trim();
  if (v === "") return { ok: true, value: null };
  return /^\d{1,12}(\.\d{1,2})?$/.test(v) ? { ok: true, value: Number(v) } : { ok: false };
}

/** What the pharmacist reads after Send. */
export function sendOutcome(po: { sentChannel?: string | null }): string {
  return po.sentChannel === "whatsapp" ? "Sent to the supplier by WhatsApp as a document link." : po.sentChannel === "email" ? "Sent to the supplier by email as a document link." : "Sent.";
}
/** Why Send was refused: 422 no contact, 409 approval needed, else the server's own reason. */
export function sendFailure(status: number | undefined, detail: string | undefined): string {
  if (status === 422) return "The supplier has no WhatsApp number or email on file. Add one in Suppliers, then send again.";
  if (status === 409) return detail || "This purchase order needs approval before it can be sent.";
  return detail || "Couldn't send the purchase order.";
}
