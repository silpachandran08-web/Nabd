// IDC-028: sensitivity labels on clinical records. The six categories match the database check constraint and
// SensitivityRules on the server; the server adds the floor labels (specialty, ICD codes) and never removes them.
export const SENSITIVITY_CATEGORIES = ["mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence"] as const;
export type SensitivityCategory = (typeof SENSITIVITY_CATEGORIES)[number];

/** The known categories of a stored label list, in the fixed order (unknown codes from a newer server are dropped). */
export function knownLabels(labels: unknown): SensitivityCategory[] {
  const set = new Set(Array.isArray(labels) ? labels : []);
  return SENSITIVITY_CATEGORIES.filter((c) => set.has(c));
}

export function toggleCategory(selected: SensitivityCategory[], c: SensitivityCategory): SensitivityCategory[] {
  return selected.includes(c) ? selected.filter((x) => x !== c) : SENSITIVITY_CATEGORIES.filter((x) => x === c || selected.includes(x));
}

/**
 * The request body, or the catalogue key of what is missing: a 5-500 character reason, and at least one category unless the record
 * already carries labels (clearing them all is the unmark; the server keeps the floor labels either way).
 */
export function markRequest(selected: SensitivityCategory[], reason: string, current: SensitivityCategory[] = []):
  { ok: true; body: { categories: SensitivityCategory[]; reason: string } } | { ok: false; error: "pickCategory" | "reasonLength" } {
  if (selected.length === 0 && current.length === 0) return { ok: false, error: "pickCategory" };
  const r = reason.trim();
  if (r.length < 5 || r.length > 500) return { ok: false, error: "reasonLength" };
  return { ok: true, body: { categories: knownLabels(selected), reason: r } };
}
