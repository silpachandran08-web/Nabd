// FIN-009: the guided tax picker for a charge head (GET /billing/tax/guided-picker) and the PATCH body it produces
// (PATCH /setup/charges/{id}/tax). React-free so the walk and the validation are unit-tested (tests/unit/fin009-tax-picker.test.mjs).

export type PickerAnswer = { label: string; nextQuestion: string | null; outcome: string | null };
export type PickerQuestion = { id: string; text: string; answers: PickerAnswer[] };
export type PickerOutcome = { id: string; taxCategory: "exempt" | "nil" | "taxable"; gstRate: number | null; note: string };
export type Picker = { jurisdiction: string; questions: PickerQuestion[]; outcomes: PickerOutcome[] };
export type TaxPreview = { baseMinor: number; taxableMinor: number; taxMinor: number; taxes: { type: string; rate: number; amountMinor: number }[] };
export type TaxHead = { id: string; taxCategory: string; sacHsn: string; gstRate: number; taxInclusive: boolean; allowedRates: number[]; preview: TaxPreview };

/** What answering `answerIndex` on question `qid` leads to: the next question, an outcome, or null when the input is unknown. */
export function step(p: Picker, qid: string, answerIndex: number): { question: PickerQuestion } | { outcome: PickerOutcome } | null {
  const a = p.questions.find((q) => q.id === qid)?.answers[answerIndex];
  if (!a) return null;
  if (a.outcome) { const outcome = p.outcomes.find((o) => o.id === a.outcome); return outcome ? { outcome } : null; }
  const question = p.questions.find((q) => q.id === a.nextQuestion);
  return question ? { question } : null;
}

/** SAC or HSN: 4 to 8 digits (the server's rule). null when valid. */
export function sacError(v: string): boolean { return !/^[0-9]{4,8}$/.test(v.trim()); }

/** A taxable head needs a rate; exempt and nil carry none. */
export function rateError(category: string, rate: string): boolean {
  return category === "taxable" && !(Number(rate) > 0 && Number(rate) <= 100);
}

export function taxBody(category: PickerOutcome["taxCategory"], sacHsn: string, rate: string, taxInclusive: boolean) {
  return { taxCategory: category, sacHsn: sacHsn.trim(), ...(category === "taxable" ? { gstRate: Number(rate) } : {}), taxInclusive };
}
