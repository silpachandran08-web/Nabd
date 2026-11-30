// PHL-025: pure rules of the pharmacist's purchase screen (unit-tested). The server computes the suggestion; this only turns
// the pharmacist's edits into draft purchase order lines and checks the supplier form.

export type SuggestionLine = { itemId?: string; suggestedQty?: number };
export type SuggestionGroup = { supplierId?: string | null; lines?: SuggestionLine[] };
export type OrderLine = { supplierId: string; itemId: string; qty: number; suggestedQty: number };

/** The POST /pharmacy/purchase-orders lines: every orderable line (it has a supplier) with its edited or suggested quantity above 0. */
export function orderLines(groups: SuggestionGroup[], edits: Record<string, string>): OrderLine[] {
  const out: OrderLine[] = [];
  for (const g of groups) {
    if (!g.supplierId) continue; // no preferred supplier: shown, not orderable until one is set
    for (const l of g.lines ?? []) {
      if (!l.itemId) continue;
      const raw = edits[l.itemId];
      const qty = raw === undefined ? (l.suggestedQty ?? 0) : Number(raw);
      if (Number.isInteger(qty) && qty > 0) out.push({ supplierId: g.supplierId, itemId: l.itemId, qty, suggestedQty: l.suggestedQty ?? 0 });
    }
  }
  return out;
}

/** What stops a quantity edit, or null ("" or "0" drops the line). */
export const qtyProblem = (raw: string): string | null => (/^\d{1,7}$/.test(raw.trim()) ? null : "Whole number");

export type SupplierDraft = { name: string; gstin: string; vatNo: string; drugLicence: string; phone: string; email: string; paymentTermsDays: string; leadTimeDays: string };
export const EMPTY_SUPPLIER: SupplierDraft = { name: "", gstin: "", vatNo: "", drugLicence: "", phone: "", email: "", paymentTermsDays: "30", leadTimeDays: "2" };

/** What stops a supplier being saved, or null. */
export function supplierProblem(d: SupplierDraft): string | null {
  if (d.name.trim() === "") return "Enter the supplier name.";
  if (d.gstin.trim() !== "" && !/^[0-9A-Z]{15}$/.test(d.gstin.trim().toUpperCase())) return "A GSTIN has 15 letters and digits.";
  if (d.email.trim() !== "" && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(d.email.trim())) return "Enter a valid email address.";
  if (!/^\d{1,3}$/.test(d.paymentTermsDays) || Number(d.paymentTermsDays) > 365) return "Payment terms are 0 to 365 days.";
  if (!/^\d{1,2}$/.test(d.leadTimeDays) || Number(d.leadTimeDays) > 90) return "Lead time is 0 to 90 days.";
  return null;
}

/** The POST /pharmacy/suppliers body: blanks are left out, numbers are numbers. */
export const supplierBody = (d: SupplierDraft) => ({
  name: d.name.trim(),
  ...(d.gstin.trim() ? { gstin: d.gstin.trim().toUpperCase() } : {}),
  ...(d.vatNo.trim() ? { vatNo: d.vatNo.trim() } : {}),
  ...(d.drugLicence.trim() ? { drugLicence: d.drugLicence.trim() } : {}),
  ...(d.phone.trim() ? { phone: d.phone.trim() } : {}),
  ...(d.email.trim() ? { email: d.email.trim() } : {}),
  paymentTermsDays: Number(d.paymentTermsDays),
  leadTimeDays: Number(d.leadTimeDays),
});

/** "GSTIN 29AB… · VAT 3001…" for a supplier or a PO, or a dash when neither is on file. */
export const taxIds = (s: { gstin?: string | null; vatNo?: string | null }): string =>
  [s.gstin ? `GSTIN ${s.gstin}` : null, s.vatNo ? `VAT ${s.vatNo}` : null].filter(Boolean).join(" · ") || "—";
