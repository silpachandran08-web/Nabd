// PLT-060: pure rules for the maintenance banner. The server decides who gets which notice (GET /maintenance-notices);
// the client only recomputes the phase as time passes between polls.
export type MaintenanceNotice = { windowId: string; startsAt: string; endsAt: string; phase: "announced" | "imminent" | "in_progress" };

export const STAFF_BANNER_MS = 60 * 60 * 1000; // staff see the banner from 1 h before the start (mirrors MaintenanceRules.STAFF_BANNER)

export function phaseAt(n: Pick<MaintenanceNotice, "startsAt" | "endsAt">, now: number): MaintenanceNotice["phase"] | "over" {
  const s = Date.parse(n.startsAt), e = Date.parse(n.endsAt);
  if (now >= e) return "over";
  if (now >= s) return "in_progress";
  return s - now <= STAFF_BANNER_MS ? "imminent" : "announced";
}

/** The notice to show now: running first, then the soonest upcoming; finished ones drop out. Null when none. */
export function pickNotice(notices: readonly MaintenanceNotice[] | undefined, now: number): (MaintenanceNotice & { live: MaintenanceNotice["phase"] }) | null {
  const rank = { in_progress: 0, imminent: 1, announced: 2 } as const;
  const live = (notices ?? [])
    .map((n) => ({ ...n, live: phaseAt(n, now) }))
    .filter((n): n is MaintenanceNotice & { live: MaintenanceNotice["phase"] } => n.live !== "over")
    .sort((a, b) => rank[a.live] - rank[b.live] || Date.parse(a.startsAt) - Date.parse(b.startsAt));
  return live[0] ?? null;
}
