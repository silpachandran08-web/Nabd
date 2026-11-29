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
