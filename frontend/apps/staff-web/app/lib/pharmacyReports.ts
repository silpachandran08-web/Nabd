// PHL-030: owner pharmacy reports, pure helpers (unit-tested in tests/unit/auto-w11-phl030-reports.test.mjs).

export type ReportTab = "valuation" | "sales" | "attach" | "movements";
export const REPORT_TABS: { id: ReportTab; label: string }[] = [
  { id: "valuation", label: "Stock valuation" },
  { id: "sales", label: "Sales and margin" },
  { id: "attach", label: "Attach rate" },
  { id: "movements", label: "Movement history" },
];

/** attach rate shown as a percentage; null means nothing was signed in the window. */
export function ratePct(rate: number | null | undefined): string {
  return rate == null ? "-" : `${(Math.round(rate * 1000) / 10).toFixed(1)}%`;
}

/** One CSV cell, quoted when needed; a leading = + - @ is neutralised so a spreadsheet never runs it. */
export function csvCell(v: unknown): string {
  let s = v == null ? "" : String(v);
  if (/^[=+@-]/.test(s) && Number.isNaN(Number(s))) s = `'${s}`;
  return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

export function toCsv(head: string[], rows: unknown[][]): string {
  return [head, ...rows].map((r) => r.map(csvCell).join(",")).join("\r\n") + "\r\n";
}
