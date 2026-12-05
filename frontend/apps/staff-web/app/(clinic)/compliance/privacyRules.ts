// PLT-047: pure helpers for the owner's privacy-request queue (unit-tested in tests/unit/s27-plt047-privacy-queue.test.mjs).
export type DsrItem = {
  requestId: string; patientId: string; patientName: string; mrn: string | null; type: "access" | "correction" | "erasure";
  status: "received" | "verifying" | "in_progress" | "awaiting_notice" | "completed" | "rejected" | "extended";
  channel: "whatsapp" | "web" | "desk"; requesterType: "patient" | "caregiver" | "desk"; receivedAt: string; dueAt: string;
  completedAt: string | null; dueSoon: boolean; overdue: boolean; reminded: boolean; lastEvent: string | null;
  caseRef?: string; details?: string | null; // COM-051: the case reference the patient was given, and the words of a WhatsApp correction
};

/** COM-051: i18n keys (common.privacyRequests.replies.<type>.<key>) of the ready replies the desk can send for a request of this type. */
export function readyReplies(type: DsrItem["type"]): string[] {
  return type === "correction" ? ["received", "applied", "refused"] : type === "erasure" ? ["received", "notice"] : ["received", "link"];
}

export type Countdown = { tone: "danger" | "warn" | "ok" | "neutral"; key: "closed" | "overdue" | "dueSoon" | "daysLeft"; days: number };

const DAY_MS = 24 * 60 * 60 * 1000;
const CLOSED = new Set(["completed", "rejected"]);

/** The chip of one request. The server decides overdue and due soon (its clock, 75% of the period); the day count is for the label only. */
export function countdown(item: Pick<DsrItem, "status" | "dueAt" | "dueSoon" | "overdue">, now: number): Countdown {
  if (CLOSED.has(item.status)) return { tone: "neutral", key: "closed", days: 0 };
  const left = Date.parse(item.dueAt) - now;
  if (item.overdue || left <= 0) return { tone: "danger", key: "overdue", days: Math.max(1, Math.floor(-left / DAY_MS)) };
  const days = Math.max(1, Math.ceil(left / DAY_MS));
  return item.dueSoon ? { tone: "warn", key: "dueSoon", days } : { tone: "ok", key: "daysLeft", days };
}

/** i18n key (common.privacyRequests.*) for a failed load, by HTTP status (0 = no answer). */
export function loadProblem(status: number): "forbidden" | "loadError" {
  return status === 403 ? "forbidden" : "loadError";
}

export const FILTERS = ["open", "all"] as const;
export type Filter = (typeof FILTERS)[number];

/** The query string of one page: the open filter is the server's "open" status; "all" sends no status. */
export function queueQuery(filter: Filter, type: DsrItem["type"] | "", cursor?: string | null): string {
  const q = new URLSearchParams();
  if (filter === "open") q.set("status", "open");
  if (type) q.set("type", type);
  if (cursor) q.set("cursor", cursor);
  const s = q.toString();
  return s ? `?${s}` : "";
}

// PLT-048: the owner's erasure review. Matches GET /v1/privacy/requests/{id}/erasure-preview and POST .../approve-erasure.
export type ErasureRow = { module: string; table: string; action: "delete" | "retain" | "deidentify" | "none"; dataClass: string | null; rows: number };
export type ErasurePreview = {
  requestId: string; patientId: string; status: DsrItem["status"]; approvedAt: string | null; scheduledFor: string | null; noticeSentAt: string | null;
  blockedReason: string | null; tables: ErasureRow[]; retention: { dataClass: string; years: number | null; basis: string }[];
  steps: { module: string; status: "pending" | "done" | "failed"; attempts: number; lastError: string | null }[];
};
export type ErasureSummary = { erased: number; deidentified: number; retained: { dataClass: string; rows: number; years: number | null }[] };

/** What the owner is shown: rows that would be deleted or de-identified, and the retained rows per legal class with their period (null = "as the law requires"). */
export function erasureSummary(p: Pick<ErasurePreview, "tables" | "retention">): ErasureSummary {
  const sum = (a: ErasureRow["action"]) => p.tables.filter((t) => t.action === a).reduce((n, t) => n + t.rows, 0);
  const byClass = new Map<string, number>();
  for (const t of p.tables) if (t.action === "retain" && t.rows > 0 && t.dataClass) byClass.set(t.dataClass, (byClass.get(t.dataClass) ?? 0) + t.rows);
  const years = (c: string) => p.retention.find((r) => r.dataClass === c)?.years ?? null;
  return { erased: sum("delete"), deidentified: sum("deidentify"), retained: [...byClass].map(([dataClass, rows]) => ({ dataClass, rows, years: years(dataClass) })) };
}

/** Only an erasure that is not yet approved, not blocked and not closed can be approved; the server enforces it again. */
export function canApproveErasure(item: Pick<DsrItem, "type" | "status">, p: Pick<ErasurePreview, "approvedAt" | "blockedReason"> | null): boolean {
  return item.type === "erasure" && ["received", "verifying", "extended"].includes(item.status) && !!p && !p.approvedAt && !p.blockedReason;
}

/** i18n key (common.privacyRequests.erasure.problem.*) for a failed preview or approval, by the server's code and HTTP status. */
export function erasureProblem(status: number, code?: string | null): "legalHold" | "invalidState" | "noMobile" | "templateNotSendable" | "stepUp" | "forbidden" | "generic" {
  if (code === "LEGAL_HOLD") return "legalHold";
  if (code === "INVALID_STATE") return "invalidState";
  if (code === "NO_MOBILE") return "noMobile";
  if (code === "TEMPLATE_NOT_SENDABLE") return "templateNotSendable";
  if (code === "STEP_UP_REQUIRED") return "stepUp";
  return status === 403 ? "forbidden" : "generic";
}

// IDC-022: resolving a correction request. Matches POST /v1/privacy/requests/{id}/decision.
export type CorrectionFields = { name: string; dob: string; gender: string; address: string };
const CORRECTABLE = ["name", "dob", "gender", "address"] as const;

/** The diff the desk is about to apply: only the fields whose edited value differs from the record (blank address clears it). */
export function correctionChanges(current: CorrectionFields, edited: CorrectionFields): Partial<CorrectionFields> {
  const out: Partial<CorrectionFields> = {};
  for (const k of CORRECTABLE) if (edited[k].trim() !== (current[k] ?? "").trim() && (k !== "name" || edited[k].trim() !== "")) out[k] = edited[k].trim();
  return out;
}

/** Apply needs at least one change and the ID check; refuse needs a reason. */
export function canSubmitCorrection(action: "apply" | "refuse", changes: Partial<CorrectionFields>, idChecked: boolean, reason: string): boolean {
  return action === "apply" ? Object.keys(changes).length > 0 && idChecked : reason.trim().length > 0;
}

/** Only an open correction that is not with a clinician can be decided from the owner's queue. */
export function canResolveCorrection(item: Pick<DsrItem, "type" | "status">): boolean {
  return item.type === "correction" && ["received", "verifying", "extended"].includes(item.status);
}

/** i18n key (common.privacyRequests.correction.problem.*) for a failed decision. */
export function correctionProblem(status: number, code?: string | null): "closed" | "invalidState" | "stepUp" | "forbidden" | "validation" | "generic" {
  if (code === "ALREADY_CLOSED") return "closed";
  if (code === "INVALID_STATE") return "invalidState";
  if (code === "STEP_UP_REQUIRED") return "stepUp";
  if (status === 400) return "validation";
  return status === 403 ? "forbidden" : "generic";
}
