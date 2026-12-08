// ADM-034: the owner's plan comparison model (GET /v1/plans/catalogue). Pure: unit-tested directly.
export type CatalogueEntry = {
  code?: string; name?: string; currency?: string; priceMinor?: number; pricingBasis?: string; modules?: string[];
  limits?: { seats?: number; branches?: number; visitsPerMonth?: number };
};
export type ComparisonPlan = {
  code: string; name: string; currency: string; priceMinor: number; pricingBasis: string; modules: ReadonlySet<string>;
  seats: number | null; branches: number | null; visitsPerMonth: number | null;
};

/** The closed module list owned by the plans domain (ADM-034); the table rows follow this order. */
export const MODULE_ORDER = [
  "queue_eta", "whatsapp_booking", "emr_erx", "billing", "pharmacy_external", "pharmacy_inhouse", "lab", "packages",
  "branded_site", "hr", "insurance", "ipd", "patient_app", "ai_safety",
] as const;

const num = (n: number | undefined): number | null => (typeof n === "number" && n > 0 ? n : null);

/** Plans in the clinic's currency (all when it is unknown), cheapest first. Entries without a code are dropped. */
export function comparisonPlans(entries: readonly CatalogueEntry[] | undefined, currency: string | null): ComparisonPlan[] {
  return (entries ?? [])
    .filter((e): e is CatalogueEntry & { code: string } => !!e.code && (!currency || e.currency === currency))
    .map((e) => ({
      code: e.code, name: e.name ?? e.code, currency: e.currency ?? "", priceMinor: e.priceMinor ?? 0, pricingBasis: e.pricingBasis ?? "per_clinic",
      modules: new Set(e.modules ?? []), seats: num(e.limits?.seats), branches: num(e.limits?.branches), visitsPerMonth: num(e.limits?.visitsPerMonth),
    }))
    .sort((a, b) => a.priceMinor - b.priceMinor || a.code.localeCompare(b.code));
}

/** Rows of the module matrix: the closed list first, then any module code a plan carries that the list does not know. */
export function moduleRows(plans: readonly ComparisonPlan[]): string[] {
  const known = new Set<string>(MODULE_ORDER);
  const extra = [...new Set(plans.flatMap((p) => [...p.modules]))].filter((m) => !known.has(m)).sort();
  return [...MODULE_ORDER.filter((m) => plans.some((p) => p.modules.has(m))), ...extra];
}
