// PHL-022: pure rules of the controlled-drug register screen (unit-tested). The server owns the numbering, the retention and
// the append-only rule; this only shapes the query and the inline correction.

/** The register types the server knows; only IN_H1 is written today, the rest read as empty. */
export const REGISTER_TYPES = [
  { type: "IN_H1", label: "Schedule H1" }, { type: "IN_X", label: "Schedule X" }, { type: "IN_NDPS", label: "NDPS" },
  { type: "SA_CONTROLLED", label: "SA controlled" }, { type: "SA_SEMI_CONTROLLED", label: "SA semi-controlled" },
  { type: "AE_CD", label: "AE controlled" }, { type: "AE_SCD", label: "AE semi-controlled" }, { type: "QA_CD", label: "QA controlled" },
] as const;

/** The fields a correction may change (the server's list); the original row is never edited. */
export const CORRECTABLE = [
  { field: "patient_name", label: "Patient name" }, { field: "patient_address", label: "Patient address" },
  { field: "prescriber_name", label: "Prescriber name" }, { field: "prescriber_reg_no", label: "Prescriber reg no" },
  { field: "rx_ref", label: "Prescription reference" }, { field: "qty", label: "Quantity" },
] as const;

export type Draft = { field: string; newValue: string; reason: string };

/** Last 30 days up to `today` (yyyy-mm-dd, the clinic's date), like the server's default. */
export function defaultRange(today: string): { from: string; to: string } {
  const d = new Date(`${today}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() - 30);
  return { from: d.toISOString().slice(0, 10), to: today };
}

export const rangeQuery = (from: string, to: string, extra: Record<string, string> = {}): string =>
  new URLSearchParams({ from, to, ...extra }).toString();

/** What stops a correction being sent, or null. */
export function draftProblem(d: Draft): string | null {
  if (!CORRECTABLE.some((c) => c.field === d.field)) return "Pick the field to correct.";
  if (d.newValue.trim() === "") return "Enter the corrected value.";
  if (d.field === "qty" && !/^[1-9]\d*$/.test(d.newValue.trim())) return "Quantity must be a whole number above zero.";
  if (d.reason.trim() === "") return "Give the reason for the correction.";
  return null;
}

/** "Corrects #12" for a correction row, else null: the inline link back to the original. */
export const linkText = (e: { entryKind?: string; correctsSeq?: number }): string | null =>
  e.entryKind === "correction" && e.correctsSeq != null ? `Corrects #${e.correctsSeq}` : null;

// PHL-024: the registers that need a witness on every row and keep a running balance (NDPS, SFDA, MOHAP/DHA, MOPH).
export const WITNESS_TYPES: readonly string[] = ["IN_NDPS", "SA_CONTROLLED", "AE_CD", "QA_CD"];
export const isWitnessType = (type: string): boolean => WITNESS_TYPES.includes(type);

/** One batch of a witness register (GET /pharmacy/registers/{type}/balances). */
export type RegisterBalance = { itemId: string; itemName?: string; batchId: string; batchNo?: string; registerBalance: number; onHand: number; matches: boolean; flagId?: string | null };

/** Batches whose register balance differs from the stock on hand: the banner counts them and each is flagged until resolved. */
export const mismatches = (rows: readonly RegisterBalance[]): RegisterBalance[] => rows.filter((r) => !r.matches || r.flagId);

/** The quantity of a witness register is never edited on a row; it moves with a witnessed stock adjustment. */
export const correctableFor = (type: string) => CORRECTABLE.filter((c) => !(isWitnessType(type) && c.field === "qty"));

/** What stops a witness-register correction going out: both halves of the second sign-off. */
export function witnessProblem(type: string, w: { approverStaffId: string; approverPin: string }): string | null {
  return isWitnessType(type) && (!w.approverStaffId || !w.approverPin) ? "The second staff member must choose their name and enter their PIN." : null;
}

/** A controlled drug lost: the regulator is told, and the loss report's reference is part of the record. */
export function lossReportProblem(method: string, controlled: boolean, ref: string): string | null {
  return method === "lost" && controlled && ref.trim() === "" ? "Enter the reference of the loss report made to the regulator." : null;
}
