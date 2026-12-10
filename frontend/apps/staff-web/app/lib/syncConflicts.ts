// PHL-037: the offline-sync conflicts inbox (GET /pharmacy/sync/conflicts). Item codes, quantities and prices only.
export type ConflictType = "oversold" | "price_changed" | "expired_batch" | "rx_unlinked" | "rx_already_dispensed" | "unverified_licence";
export type Resolution = "counted" | "acknowledged" | "attested" | "other";

export type SyncConflict = {
  id: string;
  invoiceId: string;
  invoiceNumber: string;
  type: ConflictType;
  severity: "high" | "medium" | "low";
  status: "open" | "resolved";
  suggestedAction: string;
  details: { totalShort?: number; lines?: Record<string, unknown>[] };
  raisedAt: string;
  dueAt: string | null;
  overdue: boolean;
  resolvedBy: string | null;
  resolvedAt: string | null;
  resolution: Resolution | null;
  resolutionNote: string | null;
};

export type SyncConflictPage = { items: SyncConflict[]; nextCursor: string | null; openCount: number };

export const TYPE_LABEL: Record<ConflictType, string> = {
  oversold: "Oversold",
  price_changed: "Price changed",
  expired_batch: "Expired batch",
  rx_unlinked: "Rx without a valid link",
  rx_already_dispensed: "Rx already dispensed",
  unverified_licence: "Controlled sale on an unverified drug licence",
};

export const ACTION_LABEL: Record<string, string> = {
  count_shelf: "Count the shelf",
  review_price_list: "Review the price list",
  quarantine_batch: "Quarantine the batch",
  attest_prescription: "Attest the prescription",
  review_prescription: "Review with the prescriber",
};

/** The resolution each suggested action proposes first; the pharmacist can pick another. */
export const DEFAULT_RESOLUTION: Record<string, Resolution> = {
  count_shelf: "counted",
  review_price_list: "acknowledged",
  quarantine_batch: "acknowledged",
  attest_prescription: "attested",
  review_prescription: "acknowledged",
};

export const RESOLUTION_LABEL: Record<Resolution, string> = {
  counted: "Shelf counted",
  acknowledged: "Acknowledged",
  attested: "Attested by pharmacist",
  other: "Other",
};

const num = (v: unknown) => (typeof v === "number" || typeof v === "string" ? String(v) : "");

/** One plain line per conflict: "Oversold 4", "Price changed by 10.00", the batch, or the item codes. */
export function summary(c: SyncConflict): string {
  const lines = c.details.lines ?? [];
  switch (c.type) {
    case "oversold": return `Oversold ${c.details.totalShort ?? ""} (${lines.map((l) => `${num(l.chargeCode)}: billed ${num(l.billedQty)}, short ${num(l.shortQty)}`).join("; ")})`;
    case "price_changed": return lines.map((l) => `${num(l.chargeCode)}: device ${num(l.deviceUnitPrice)}, price list ${num(l.serverUnitPrice)}, difference ${num(l.difference)}`).join("; ");
    case "expired_batch": return lines.map((l) => `${num(l.chargeCode)}: batch ${num(l.batchNo)} expired ${num(l.expiryDate)}`).join("; ");
    default: return lines.map((l) => num(l.chargeCode)).join(", ");
  }
}
