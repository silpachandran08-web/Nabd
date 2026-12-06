// PHL-005: pure helpers of the stock screen (no React, so node:test covers them).

export type StockItem = { itemId: string; code: string; name: string; scheduleClass: string | null; onHand: number; nearestExpiry: string | null; batchCount: number; expiryUnknown: boolean; value: number | null };
export type StockBatchRow = { batchId: string; batchNo: string | null; expiryDate: string | null; mrp: number | null; purchaseRate: number | null; qtyOnHand: number; status: string; location: string | null; expiryUnknown: boolean };

/** "06/2027" for a date; "Expiry unknown" for the migrated OPENING batch (no expiry), so the pharmacist is prompted to split it. */
export function expiryLabel(date: string | null | undefined): string {
  if (!date) return "Expiry unknown";
  const [y, m] = date.split("-");
  return y && m ? `${m}/${y}` : date;
}

/** Whole days from `today` (YYYY-MM-DD) to `date`; negative once expired. */
export function daysTo(date: string, today: string): number {
  return Math.round((Date.parse(`${date}T00:00:00Z`) - Date.parse(`${today}T00:00:00Z`)) / 86_400_000);
}

export type ExpiryTone = "expired" | "soon" | "ok" | "unknown";
export function expiryTone(date: string | null | undefined, today: string, soonDays = 90): ExpiryTone {
  if (!date) return "unknown";
  const d = daysTo(date, today);
  return d < 0 ? "expired" : d <= soonDays ? "soon" : "ok";
}

/** The expiry a month-precision input means: "2027-06" is stored as the last day of June. Full dates pass through. */
export function expiryInput(v: string): string | null {
  const s = v.trim();
  return /^\d{4}-(0[1-9]|1[0-2])(-\d{2})?$/.test(s) ? s : null;
}

/** GET /pharmacy/stock query string. */
export function stockQuery(q: string, expiringWithinDays: string, cursor: string | null): string {
  const p = new URLSearchParams({ limit: "50" });
  if (q.trim()) p.set("q", q.trim());
  if (/^\d{1,4}$/.test(expiringWithinDays)) p.set("expiringWithinDays", expiringWithinDays);
  if (cursor) p.set("cursor", cursor);
  return p.toString();
}
