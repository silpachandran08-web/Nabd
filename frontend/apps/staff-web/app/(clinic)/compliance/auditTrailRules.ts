// PLT-040: pure helpers of the owner's audit screen (query building, labels, download name), kept apart so they run under node --test.
export type Kind = "all" | "write" | "read";
export type Subject = { type: "all" } | { type: "patient"; id: string } | { type: "staff"; id: string };
export type Period = { from: string; to: string }; // yyyy-mm-dd, local days, both inclusive

const DAY = 86_400_000;

/** yyyy-mm-dd of a local date. */
export function dayString(d: Date): string {
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

/** The last `days` days up to and including today (local). */
export function lastDays(days: number, now: Date): Period {
  return { from: dayString(new Date(now.getTime() - (days - 1) * DAY)), to: dayString(now) };
}

/** Local start of `from` and the local start of the day after `to`, as ISO instants; null when a date is missing or the range is reversed. */
export function periodBounds(p: Period): { from: string; to: string } | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(p.from) || !/^\d{4}-\d{2}-\d{2}$/.test(p.to)) return null;
  const from = new Date(`${p.from}T00:00:00`);
  const toDay = new Date(`${p.to}T00:00:00`);
  if (Number.isNaN(from.getTime()) || Number.isNaN(toDay.getTime()) || toDay < from) return null;
  toDay.setDate(toDay.getDate() + 1);
  return { from: from.toISOString(), to: toDay.toISOString() };
}

/** True when the period is longer than the server's 13-month cap (it answers 400 RANGE_TOO_LARGE). */
export function tooLong(p: Period): boolean {
  const b = periodBounds(p);
  if (!b) return false;
  const limit = new Date(b.from);
  limit.setMonth(limit.getMonth() + 13);
  return new Date(b.to) > limit;
}

export type Filters = { subject: Subject; kind: Kind; action: string; period: Period };

/** Query string for GET /audit/events (without the leading "?"). Nothing PHI goes in it but ids. */
export function eventsQuery(f: Filters, cursor?: string | null): string | null {
  const b = periodBounds(f.period);
  if (!b) return null;
  const q = new URLSearchParams({ from: b.from, to: b.to, kind: f.kind, limit: "50" });
  if (f.subject.type === "patient") q.set("patientId", f.subject.id);
  if (f.subject.type === "staff") q.set("actorId", f.subject.id);
  if (f.action.trim()) q.set("action", f.action.trim());
  if (cursor) q.set("cursor", cursor);
  return q.toString();
}

/** Body of POST /audit/exports for the same filters. */
export function exportBody(f: Filters): { format: "csv"; filters: Record<string, string> } | null {
  const b = periodBounds(f.period);
  if (!b) return null;
  const filters: Record<string, string> = { from: b.from, to: b.to, kind: f.kind };
  if (f.subject.type === "patient") filters.patientId = f.subject.id;
  if (f.subject.type === "staff") filters.actorId = f.subject.id;
  if (f.action.trim()) filters.action = f.action.trim();
  return { format: "csv", filters };
}

export function exportFileName(p: Period): string {
  return `audit-${p.from}-to-${p.to}.csv`;
}
