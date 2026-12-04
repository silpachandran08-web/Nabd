// PHL-049: the doctor's lab results inbox: shapes and the pure rules (unit-tested in tests/unit/w2-phl049-lab-inbox.test.mjs).
// The server decides who sees what (the ordering doctor's own reports; lab:release holders see the held-back list); this only orders and words it.

export type ReportItem = {
  id: string; orderId: string; patientId: string; patientName: string; version: number; updated: boolean;
  status: "withheld" | "released" | "superseded"; sensitive: boolean; critical: boolean; createdAt: string; releasedAt?: string | null;
  releaseMode?: string | null; patientNotice?: string | null; dueAt?: string | null; acknowledged: boolean;
};
export type Inbox = { items: ReportItem[]; unread: number };

/** Critical first, then not yet seen, then newest: the abnormal and the new on top. */
export function sortInbox(items: readonly ReportItem[]): ReportItem[] {
  return [...items].sort((a, b) => Number(b.critical) - Number(a.critical) || Number(a.acknowledged) - Number(b.acknowledged)
    || b.createdAt.localeCompare(a.createdAt));
}

/** Where the report stands with the patient, in words (never colour alone). */
export function patientState(r: ReportItem): string {
  if (r.status === "released") {
    const how = r.releaseMode === "auto" ? "released automatically" : r.releaseMode === "timer" ? "released after the waiting time" : r.releaseMode === "amended" ? "updated report sent" : "released";
    const notice = r.patientNotice === "blocked" ? "; the patient could not be messaged (no consent)" : r.patientNotice === "failed" ? "; the message failed" : "";
    return `With the patient: ${how}${notice}`;
  }
  if (r.status === "withheld") return r.sensitive ? "Held back: a sensitive test is released by a person only" : r.dueAt ? "Held back until you release it or the waiting time ends" : "Held back until you release it";
  return "Replaced by a newer version";
}

/** The release button: a held-back report, for someone who may release. */
export const canRelease = (r: ReportItem, perms: readonly string[]): boolean =>
  r.status === "withheld" && (perms.includes("lab:order") || perms.includes("lab:release"));
