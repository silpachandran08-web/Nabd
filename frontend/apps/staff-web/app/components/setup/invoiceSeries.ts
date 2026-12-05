// FIN-006.4: pure rules of the invoice-number-series setup (GET /organization/invoice-series, PUT /organization/invoice-series/{kind}).
export type SeriesKind = "invoice" | "credit_note" | "receipt";
export type Series = { id: string; kind: SeriesKind; prefix: string; fiscalYear: string; nextNumber: number; prefixPattern: string | null; fyStartMonth: number; pad: number };

/** A pattern is 1-40 characters of letters, digits, / - _ and a {FY} marker (the server's INVALID_PREFIX_PATTERN is the last word). */
export const validPattern = (v: string): boolean => /^[A-Za-z0-9/_-]*(\{FY\})?[A-Za-z0-9/_-]*$/.test(v) && v.length >= 1 && v.length <= 40;

/** Example number: the pattern with {FY} replaced by the current series' financial year, then the next number, padded. */
export function preview(pattern: string, s: Pick<Series, "fiscalYear" | "nextNumber" | "pad">): string {
  return pattern.replace("{FY}", s.fiscalYear) + String(s.nextNumber).padStart(s.pad, "0");
}

/** i18n key under billing.invoiceSeries.error.* for a refused save, else null. */
export function seriesErrorKey(problem: unknown): string | null {
  const code = (problem && typeof problem === "object" ? (problem as { code?: unknown }).code : null);
  const map: Record<string, string> = { SERIES_IN_USE: "inUse", NUMBER_TOO_LONG: "tooLong", INVALID_PREFIX_PATTERN: "pattern", INVALID_TAX_REGISTRATION: "taxReg" };
  return typeof code === "string" ? map[code] ?? null : null;
}
