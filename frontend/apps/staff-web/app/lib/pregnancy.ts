// CLN-056: pregnancy timeline and badge model for the GYN home and today's list. Pure functions; the server computes the dates and repeats every rule.
export type AncStatus = "due" | "completed" | "past_window";
export type AncItem = { id: string; code: string; dueFrom: string; dueTo: string; status: AncStatus; completedOn?: string | null };
export type Episode = {
  episodeId: string;
  status: "active" | "closed";
  edd: string;
  eddLmp: string;
  eddScan?: string | null;
  eddSource: "lmp" | "scan";
  gaDays?: number | null;
  ancSchedule: AncItem[];
};

/** "10w 3d" from a gestational age in days; "" when unknown or negative. */
export function gaLabel(gaDays: number | null | undefined): string {
  if (gaDays == null || !Number.isInteger(gaDays) || gaDays < 0) return "";
  return `${Math.floor(gaDays / 7)}w ${gaDays % 7}d`;
}

/** The badge on today's list: the week the patient is in, e.g. "ANC 10w". */
export function badgeLabel(gaWeeks: number | null | undefined): string {
  return gaWeeks == null || gaWeeks < 0 ? "" : `ANC ${gaWeeks}w`;
}

/** True when the dating-scan EDD is the working one but differs from the LMP EDD (show the choice and let the doctor switch back). */
export function scanChosen(e: Pick<Episode, "eddSource" | "eddScan">): boolean {
  return e.eddSource === "scan" && !!e.eddScan;
}

/** The next ANC visit still to do: the earliest "due" item (past-window and completed items are history). */
export function nextAnc(items: AncItem[]): AncItem | null {
  return [...items].filter((i) => i.status === "due").sort((a, b) => a.dueTo.localeCompare(b.dueTo))[0] ?? null;
}

/** Whole days an item is past its window on `today` (YYYY-MM-DD); 0 when not past. */
export function daysOverdue(item: Pick<AncItem, "dueTo" | "status">, today: string): number {
  if (item.status !== "due") return 0;
  const ms = Date.parse(`${today}T00:00:00Z`) - Date.parse(`${item.dueTo}T00:00:00Z`);
  return Math.max(0, Math.round(ms / 86_400_000));
}
