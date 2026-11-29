// PHL-047: result entry grid: shapes and the pure rules (unit-tested in tests/unit/s28-phl047-lab-results.test.mjs).
// The server decides the stored flag (LabRangeService) and the delta check; preview() only gives the answer while typing.
import type { RangeBand } from "./labRanges";

export type Flag = "N" | "L" | "H" | "C";
export type Point = { value?: number | null; valueText?: string | null; flag?: Flag | null; at: string };
export type Current = { id: string; value?: number | null; valueText?: string | null; flag?: Flag | null; deltaFlag: boolean; calculated: boolean; status: string; comment?: string | null };
export type Row = {
  orderItemId: string; testId: string; code: string; name: string; unit?: string | null; decimals?: number | null; calculation?: string | null;
  measurableLow?: number | null; measurableHigh?: number | null; range?: RangeBand | null; rangeVersion: number; current?: Current | null; history: Point[];
};
export type Sheet = { sampleId: string; accession: string; sampleStatus: string; orderId: string; patientId: string; rows: Row[] };
export type Saved = { id: string; orderItemId: string; value?: number | null; valueText?: string | null; flag?: Flag | null; deltaFlag: boolean; calculated: boolean };

/** What the person typed for a row: the value as text (decimal point or comma) and the comment. */
export type Draft = { value: string; comment: string };

/** null for blank or not a number. */
export function parseValue(s: string): number | null {
  const t = s.trim().replace(",", ".");
  return /^-?\d{1,12}(\.\d{1,6})?$/.test(t) ? Number(t) : null;
}

/** The flag of a value against the patient's band, as the server computes it: null without a limit that applies. */
export function preview(v: number | null, band?: RangeBand | null): Flag | null {
  if (v == null || !band) return null;
  if (band.criticalLow != null && v <= band.criticalLow) return "C";
  if (band.criticalHigh != null && v >= band.criticalHigh) return "C";
  if (band.low != null && v < band.low) return "L";
  if (band.high != null && v > band.high) return "H";
  return band.low == null && band.high == null ? null : "N";
}

export const outsideMeasurable = (v: number | null, r: Pick<Row, "measurableLow" | "measurableHigh">): boolean =>
  v != null && ((r.measurableLow != null && v < r.measurableLow) || (r.measurableHigh != null && v > r.measurableHigh));

/** The range as text: "4 - 11", "< 130", "> 40". Empty when there is none. */
export function rangeText(b?: RangeBand | null): string {
  if (!b) return "";
  if (b.text) return b.text;
  if (b.low != null && b.high != null) return `${b.low} - ${b.high}`;
  if (b.high != null) return `< ${b.high}`;
  if (b.low != null) return `> ${b.low}`;
  return "";
}

/** The inputs start from what is saved. */
export const draftOf = (r: Row): Draft => ({ value: r.current?.value == null ? (r.current?.valueText ?? "") : String(r.current.value), comment: r.current?.comment ?? "" });

export type Check = "skip" | "commentRequired" | "invalid" | "send";
/** What to do when the person leaves the value or comment box: nothing, ask for the comment, refuse a non-number, or save. */
export function check(r: Row, d: Draft): Check {
  if (r.calculation || !d.value.trim()) return "skip";
  const v = parseValue(d.value);
  if (v == null) return "invalid";
  if (outsideMeasurable(v, r) && !d.comment.trim()) return "commentRequired";
  const s = draftOf(r);
  return v === parseValue(s.value) && d.comment.trim() === s.comment.trim() ? "skip" : "send";
}

export function entryOf(r: Row, d: Draft): { orderItemId: string; value: number; comment?: string } {
  const comment = d.comment.trim();
  return { orderItemId: r.orderItemId, value: parseValue(d.value) as number, ...(comment && outsideMeasurable(parseValue(d.value), r) ? { comment } : {}) };
}

/** Change from the last result in percent, null when there is none or it was zero. */
export function deltaPct(v: number | null, prev?: number | null): number | null {
  return v == null || prev == null || prev === 0 ? null : Math.round(((v - prev) / Math.abs(prev)) * 1000) / 10;
}
