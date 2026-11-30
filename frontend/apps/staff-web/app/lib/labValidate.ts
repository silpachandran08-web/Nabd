// PHL-048: pathologist validation queue and amendment: shapes and the pure rules (unit-tested in tests/unit/s28-phl048-lab-validate.test.mjs).
// The server is the authority (403 same-user-validation, 409 qc-failed); these rules only explain up front why a row cannot be picked.

export type QueueResult = {
  id: string; testCode: string; testName: string; value?: number | null; valueText?: string | null; unit?: string | null;
  flag?: string | null; deltaFlag: boolean; calculated: boolean; comment?: string | null; qcStatus: string; ownEntry: boolean; status: string;
};
export type QueueSample = { sampleId: string; accession: string; orderId: string; patientId: string; priority: string; collectedAt?: string | null; results: QueueResult[] };
export type Queue = { samples: QueueSample[]; singlePersonValidation: boolean };
export type Validated = { resultIds: string[]; selfValidated: boolean };
export type Amended = { id: string; version: number; flag?: string | null };

export const isCritical = (flag?: string | null): boolean => flag === "C" || flag === "HH" || flag === "LL";

/** Why a result cannot be validated, or null when it can. */
export function blockReason(r: QueueResult, singlePerson: boolean): string | null {
  if (r.qcStatus === "failed") return `QC failed for analyte ${r.testName}`;
  if (r.ownEntry && !singlePerson) return "You entered this result; another person must validate it";
  return null;
}

/** The ids of a sample that can be validated, for "validate sample". */
export const selectable = (s: QueueSample, singlePerson: boolean): string[] =>
  s.results.filter((r) => blockReason(r, singlePerson) == null).map((r) => r.id);

export const pinProblem = (pin: string): string | null => (/^\d{4,8}$/.test(pin) ? null : "Enter your 4 to 8 digit PIN");

/** The value as text: the number or the text result, then the unit. */
export const valueText = (r: Pick<QueueResult, "value" | "valueText" | "unit">): string =>
  `${r.value != null ? r.value : (r.valueText ?? "")}${r.unit ? ` ${r.unit}` : ""}`.trim();

export type AmendDraft = { value: string; reason: string; pin: string };
/** The body of POST /lab/results/{id}/amendments, or the first problem with the draft. */
export function amendBody(d: AmendDraft, numeric: boolean): { body: { value?: number; valueText?: string; reason: string; pin: string } } | { problem: string } {
  const v = d.value.trim();
  if (!v) return { problem: "Enter the corrected value" };
  if (numeric && !/^-?\d{1,12}([.,]\d{1,6})?$/.test(v)) return { problem: "Enter a number" };
  if (!d.reason.trim()) return { problem: "Enter the reason for the amendment" };
  const pin = pinProblem(d.pin);
  if (pin) return { problem: pin };
  return { body: { ...(numeric ? { value: Number(v.replace(",", ".")) } : { valueText: v }), reason: d.reason.trim(), pin: d.pin } };
}

/** The message for a refused validation or amendment; null means use the server's own text. */
export function refusal(status: number, slug?: string): string | null {
  if (status === 403 && slug?.endsWith("same-user-validation")) return "You entered one of these results. Another person must validate it.";
  if (status === 409 && slug?.endsWith("qc-failed")) return null; // the server names the analyte
  if (status === 409 && slug?.endsWith("not-released")) return "Only a released result can be amended.";
  if (status === 422 && slug?.endsWith("pin-invalid")) return "Your PIN was not accepted. Nothing was changed.";
  return null;
}
