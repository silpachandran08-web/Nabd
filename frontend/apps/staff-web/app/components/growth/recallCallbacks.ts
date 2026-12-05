// COM-055: the desk callback list and the owner's recall results. Pure rules, no I/O.
export type CallbackItem = {
  kind: "recall" | "missed_follow_up"; recallId: string | null; appointmentId: string | null;
  patient: { id: string; name: string; phone: string | null }; doctor: { id: string; name: string | null } | null;
  reasonLabel: string | null; dueDate: string; daysOverdue: number; messagesSent: number; attempts: number;
  lastOutcome: string | null; tryAgainDate: string | null;
};
export type CallbackPage = { items: CallbackItem[]; nextCursor: string | null };
export type Outcome = "booked" | "declined" | "no_answer" | "wrong_number" | "snoozed" | "closed";
export const OUTCOMES: readonly Outcome[] = ["booked", "declined", "no_answer", "wrong_number", "snoozed", "closed"];

export type RecallReportRow = { key: string; label: string; due: number; messaged: number; booked: number; conversionPct: number; revenueMinor: number };
export type RecallReport = { month: string; groupBy: "rule" | "doctor"; currency: string | null; rows: RecallReportRow[] };

/** Only recalls take a call outcome (a missed follow-up is rebooked from the schedule); the server refuses anything else. */
export const canLogOutcome = (i: CallbackItem): boolean => i.kind === "recall" && i.recallId !== null;

/** tel: link from the number on file; digits and a leading + only, nothing when there is no number. */
export function telHref(phone: string | null | undefined): string | null {
  const n = (phone ?? "").replace(/[^\d+]/g, "");
  return /^\+?\d{6,15}$/.test(n) ? `tel:${n}` : null;
}

/** The request body for one button: snooze is 7 days (the story), a 'no answer' takes the server's try-again default. */
export function outcomeBody(o: Outcome): { outcome: Outcome; snoozeDays?: number } {
  return o === "snoozed" ? { outcome: o, snoozeDays: 7 } : { outcome: o };
}

/** The current month as YYYY-MM for the report's month picker. */
export const monthOf = (d: Date): string => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}`;

/** Totals row of the report: the same numbers as the rows added up, so the screen reconciles with the orders. */
export function reportTotals(rows: RecallReportRow[]): RecallReportRow {
  const due = rows.reduce((a, r) => a + r.due, 0), booked = rows.reduce((a, r) => a + r.booked, 0);
  return { key: "total", label: "", due, messaged: rows.reduce((a, r) => a + r.messaged, 0), booked,
    conversionPct: due === 0 ? 0 : Math.round((booked * 1000) / due) / 10, revenueMinor: rows.reduce((a, r) => a + r.revenueMinor, 0) };
}
