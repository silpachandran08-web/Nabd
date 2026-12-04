// PHL-045: the sample collection screen's rules. Pure, so they are unit tested (tests/unit/w4-phl045-lab-collection.test.mjs).
// shortcut: the plan types are written here, not imported from the generated client, so the screen does not wait for a client regeneration.

export type PlanItem = { itemId: string; code: string; name: string };
export type PlanContainer = { container: string; sampleType?: string | null; drawSequence?: number | null; items: PlanItem[] };
export type CollectionPlan = {
  orderId: string; patientId: string; patientName: string; mrn?: string | null;
  fastingRequiredHours?: number | null; containers: PlanContainer[];
};
export type CollectedSample = { sampleId: string; accession: string; container: string };

/** How the collector confirmed who the patient is: two identifiers, name plus one of these. */
export const IDENTITY_METHODS = ["name_dob", "name_phone", "name_mrn"] as const;
export type IdentityMethod = (typeof IDENTITY_METHODS)[number];

export const FASTING_MAX = 24;

/** null = fine; "missing" = the order needs fasting and no hours were entered; "range" = not a whole number from 0 to 24. */
export function hoursError(plan: Pick<CollectionPlan, "fastingRequiredHours">, hours: string): "missing" | "range" | null {
  const h = hours.trim();
  if (!h) return plan.fastingRequiredHours ? "missing" : null;
  if (!/^\d{1,2}$/.test(h) || Number(h) > FASTING_MAX) return "range";
  return null;
}

/** The warning case: fasting is required and the hours entered are below it. The sample is then marked non-fasting on the report. */
export function belowFasting(plan: Pick<CollectionPlan, "fastingRequiredHours">, hours: string): boolean {
  const need = plan.fastingRequiredHours;
  return !!need && hoursError(plan, hours) === null && Number(hours.trim() || 0) < need;
}

/** Containers in the server's order of draw, each with every item it serves. */
export function collectBody(plan: CollectionPlan, method: IdentityMethod, hours: string, now: Date) {
  return {
    identityCheck: { method },
    fastingHours: hours.trim() ? Number(hours.trim()) : undefined,
    containers: plan.containers.map((c) => ({ container: c.container, testItemIds: c.items.map((i) => i.itemId) })),
    collectedAt: now.toISOString(),
  };
}

/** 409 from the plan or the collection: someone else already collected, or the order was cancelled. */
export const isConflict = (e: unknown): boolean => (e as { status?: number } | null)?.status === 409;
