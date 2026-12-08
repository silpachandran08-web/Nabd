// CLN-015: the doctor's results inbox: shapes and the pure rules (unit-tested in tests/unit/cln015-results-inbox.test.mjs).
// The server decides who sees what and owns the critical-value clock (the lab's PHL-050 deadline); the screen only orders and words it.

export type InboxFilter = "new" | "critical" | "all";
export type ResultFlag = "normal" | "abnormal" | "critical";
export type ResultStatus = "new" | "reviewed" | "critical_acknowledged";
export type ResultItem = {
  id: string; patientId: string; patient: string; sourceKind: "lab" | "upload"; test: string; value?: string | null; flag: ResultFlag; status: ResultStatus;
  releasedAt: string; ackDueAt?: string | null; addToNextVisit: boolean; messagedAt?: string | null;
};
export type ResultsPage = { items: ResultItem[]; nextCursor?: string | null; newCount: number; criticalCount: number };

export const FILTERS: readonly InboxFilter[] = ["new", "critical", "all"];
export const MAX_PAGES = 20; // the inbox follows the cursor up to this many pages of 25, then says there is more

/** A critical result still to acknowledge: it needs a read-back, not just "reviewed". */
export const needsReadBack = (r: Pick<ResultItem, "flag" | "status">): boolean => r.flag === "critical" && r.status === "new";

/** mm:ss left until the acknowledgement deadline; "overdue mm:ss" after it; null when the lab gave no deadline. */
export function countdown(deadline: string | null | undefined, now: number): { text: string; overdue: boolean } | null {
  if (!deadline) return null;
  const ms = Date.parse(deadline) - now;
  if (Number.isNaN(ms)) return null;
  const s = Math.floor(Math.abs(ms) / 1000);
  const text = `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
  return { text, overdue: ms < 0 };
}

/** Critical still to acknowledge first (the server already sends them so; kept for rows merged from several pages), then newest first. */
export function sortItems(items: readonly ResultItem[]): ResultItem[] {
  const rank = (r: ResultItem) => (needsReadBack(r) ? 0 : 1);
  return [...items].sort((a, b) => rank(a) - rank(b) || (rank(a) === 0 ? a.releasedAt.localeCompare(b.releasedAt) : b.releasedAt.localeCompare(a.releasedAt)) || a.id.localeCompare(b.id));
}

/** Pages are merged by id so a refetch or a live refresh never shows a row twice. */
export function mergePages(pages: readonly ResultsPage[]): ResultItem[] {
  const seen = new Map<string, ResultItem>();
  for (const p of pages) for (const r of p.items) seen.set(r.id, r);
  return sortItems([...seen.values()]);
}

/** Why the acknowledgement cannot be sent yet (a message key), or null. */
export function ackProblem(r: Pick<ResultItem, "flag" | "status">, readBack: string): "readBackMissing" | "alreadyDone" | null {
  if (r.status !== "new") return "alreadyDone";
  return needsReadBack(r) && !readBack.trim() ? "readBackMissing" : null;
}

export const ackBody = (r: Pick<ResultItem, "flag" | "status">, readBack: string, addToNextVisit: boolean) =>
  needsReadBack(r) ? { outcome: "critical_acknowledged" as const, readBack: readBack.trim(), addToNextVisit } : { outcome: "reviewed" as const, addToNextVisit };

/** The server's own reason keys the refusal text; unknown ones fall back to its detail. */
export function refusalKey(status: number, code?: string | null): "alreadyDone" | "notLicensed" | "licenceExpired" | "notPrescriber" | "noConsent" | null {
  if (status === 409 && code === "ALREADY_ACKNOWLEDGED") return "alreadyDone";
  if (status === 409 && code === "NO_CONSENT") return "noConsent";
  if (status === 403 && code === "not-licensed-clinician") return "notLicensed";
  if (status === 403 && code === "licence-expired") return "licenceExpired";
  if (status === 403 && code === "not-prescriber") return "notPrescriber";
  return null;
}

/** The R shortcut: only on the list or detail, never while typing in a field. */
export function isReviewKey(e: { key: string; ctrlKey?: boolean; metaKey?: boolean; altKey?: boolean; target?: object | null }): boolean { // object: a DOM KeyboardEvent's EventTarget is not narrowed to the two fields read below
  if (e.key.toLowerCase() !== "r" || e.ctrlKey || e.metaKey || e.altKey) return false;
  const t = e.target as { tagName?: string; isContentEditable?: boolean } | null | undefined;
  const tag = t?.tagName?.toUpperCase();
  return !(tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || t?.isContentEditable);
}

export const messageBody = (text: string, lang: string | null) => ({ text: text.trim(), ...(lang ? { lang } : {}) });
export const messageProblem = (text: string): "textMissing" | "textTooLong" | null => (!text.trim() ? "textMissing" : text.trim().length > 1000 ? "textTooLong" : null);
