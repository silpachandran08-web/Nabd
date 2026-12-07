// FIN-037: pure helpers of the cashless pre-authorisation board (statuses, SLA timer, forms, error keys). Unit-tested; no React here.

export const STATUSES = ["draft", "submitted", "queried", "approved", "partially_approved", "rejected", "cancelled", "expired"] as const;
export type Status = (typeof STATUSES)[number];
const OPEN = new Set<string>(["draft", "submitted", "queried"]);
const APPROVED = new Set<string>(["approved", "partially_approved"]);

export type ProcedureView = { code: string | null; description: string; inPackage: boolean | null; packageName: string | null; packageRateMinor: number | null };
export type Preauth = {
  id: string; patientId: string; patientName: string | null; visitId: string | null; policyId: string; payerName: string; payerKind: string; parentId: string | null;
  externalRef: string | null; status: Status; diagnosisCodes: string[]; procedures: ProcedureView[]; reason: string | null; requestedMinor: number;
  approvedMinor: number | null; currency: string; documentIds: string[]; queryText: string | null; slaDueAt: string | null; slaBreached: boolean; attempts: number;
  lastError: string | null; patientShareEstimateMinor: number | null; decidedAt: string | null; createdAt: string;
};
export type PreauthEvent = { id: string; kind: string; message: string | null; documentIds: string[]; approvedMinor: number | null; createdAt: string };
export type PreauthList = { items: Preauth[]; asOf: string };
export type PreauthDetail = {
  patientId: string; preauth: Preauth; enhancements: Preauth[]; events: PreauthEvent[]; cumulativeApprovedMinor: number; cumulativeRequestedMinor: number;
  patientShareEstimateMinor: number | null; asOf: string;
};

export const isOpen = (s: string): boolean => OPEN.has(s);
export const isApproved = (s: string): boolean => APPROVED.has(s);

/** Tone of a status pill: ok = approved, warn = waiting on the desk or the insurer, bad = rejected / expired, muted = withdrawn or queued. */
export function statusTone(s: string): "ok" | "warn" | "bad" | "muted" {
  if (APPROVED.has(s)) return "ok";
  if (s === "queried" || s === "submitted") return "warn";
  if (s === "rejected" || s === "expired") return "bad";
  return "muted";
}

/** The insurer's decision-time target as the desk reads it: null = the market sets none; late = past it while still open; minutes left otherwise. */
export function slaState(p: Pick<Preauth, "status" | "slaDueAt">, asOfMs: number): { kind: "none" | "late" | "left"; minutes: number } {
  if (!p.slaDueAt || !isOpen(p.status)) return { kind: "none", minutes: 0 };
  const diff = Math.round((Date.parse(p.slaDueAt) - asOfMs) / 60000);
  return diff < 0 ? { kind: "late", minutes: -diff } : { kind: "left", minutes: diff };
}

/** A status as the board's filter chips and the pre-auth detail call it: how many of each status are in the list. */
export function countByStatus(items: Pick<Preauth, "status">[]): Record<string, number> {
  const out: Record<string, number> = {};
  for (const i of items) out[i.status] = (out[i.status] ?? 0) + 1;
  return out;
}

/** Procedures outside the government scheme's package list: warned before the request is sent. */
export const outsidePackage = (procs: ProcedureView[]): ProcedureView[] => procs.filter((p) => p.inPackage === false);

/** Major units of an amount in the request's currency: the currency's own decimals (2 for most, 3 for KWD/BHD/OMR, 0 for JPY) from Intl, never a fixed 100. */
export function major(minor: number, currency: string): number {
  let digits = 2;
  try { digits = new Intl.NumberFormat("en", { style: "currency", currency }).resolvedOptions().maximumFractionDigits ?? 2; } catch { /* unknown code: keep 2 */ }
  return minor / 10 ** digits;
}

export type ProcedureInput = { code?: string; description: string };

/** One procedure per line: "CODE - description" (a code is optional outside government schemes) or just the description. */
export function parseProcedures(text: string): ProcedureInput[] {
  return text.split("\n").map((l) => l.trim()).filter(Boolean).map((l) => {
    const m = /^([A-Za-z0-9._-]{1,40})\s+-\s+(.+)$/.exec(l);
    return m ? { code: m[1], description: m[2].trim() } : { description: l };
  });
}

/** ICD-10 codes separated by commas, spaces or new lines, upper-cased and de-duplicated. */
export function parseDiagnosis(text: string): string[] {
  return [...new Set(text.split(/[\s,;]+/).map((c) => c.trim().toUpperCase()).filter(Boolean))];
}

const ICD = /^[A-Z][0-9]{2}(\.[A-Z0-9]{1,4})?$/;
export type PreauthForm = { policyId: string; diagnosis: string; procedures: string; amount: string; documentIds: string[] };
export const EMPTY_FORM: PreauthForm = { policyId: "", diagnosis: "", procedures: "", amount: "", documentIds: [] };

/** An amount in major units with at most the currency's decimals (default 2); positive. */
export const validAmount = (s: string, decimals = 2): boolean => new RegExp(`^\\d{1,12}(\\.\\d{1,${decimals}})?$`).test(s.trim()) && Number(s) > 0;

/** i18n keys (billing.preauth.form.errors.*) of what is wrong with the form; empty = can be sent. */
export function validateForm(f: PreauthForm, decimals = 2): string[] {
  const out: string[] = [];
  if (!f.policyId) out.push("policy");
  const dx = parseDiagnosis(f.diagnosis);
  if (dx.length === 0 || dx.some((c) => !ICD.test(c))) out.push("diagnosis");
  if (parseProcedures(f.procedures).length === 0) out.push("procedures");
  if (!validAmount(f.amount, decimals)) out.push("amount");
  if (f.documentIds.length === 0) out.push("documents");
  return out;
}

export function toRequest(visitId: string, f: PreauthForm) {
  return { visitId, policyId: f.policyId, diagnosisCodes: parseDiagnosis(f.diagnosis), procedures: parseProcedures(f.procedures), estimatedAmount: f.amount.trim(), documentIds: f.documentIds };
}

/** i18n key (billing.preauth.errors.*) for a failed pre-auth call. */
export function preauthErrorKey(e: unknown): string {
  const status = (e as { status?: number } | null)?.status;
  const code = (e as { problem?: { code?: unknown } } | null)?.problem?.code;
  switch (code) {
    case "MISSING_REQUIRED_DOCS": return "missingDocs";
    case "OPEN_PREAUTH_EXISTS": return "openExists";
    case "PREAUTH_NOT_APPROVED": return "notApproved";
    case "NO_OPEN_QUERY": return "noOpenQuery";
    case "PREAUTH_NOT_AVAILABLE": return "notAvailable";
    case "PAYER_NOT_ONBOARDED": return "payerNotOnboarded";
    case "PROCEDURE_CODE_REQUIRED": return "procedureCode";
    case "INVALID_AMOUNT": return "invalidAmount";
    case "PREAUTH_NOT_CANCELLABLE": return "notCancellable";
    case "POLICY_EXPIRED": case "POLICY_NOT_STARTED": case "POLICY_ENDED": case "PLAN_REQUIRED": case "POLICY_UNKNOWN": return "policy";
    default: return status === 403 ? "forbidden" : "generic";
  }
}
