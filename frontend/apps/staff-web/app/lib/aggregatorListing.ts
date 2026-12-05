// ACC-051: the owner's find-a-doctor listing switch. Pure helpers (the screen holds no other rules).
export type Listing = { listed: boolean; changedAt: string | null; effectiveBy: string | null };

/** The request that flips the current state. */
export const flip = (l: Listing) => ({ listed: !l.listed });

/** The state shown: the pill key, the action key, and the change time (null when it was never changed). */
export function listingView(l: Listing): { state: "on" | "off"; action: "turnOff" | "turnOn"; changedAt: string | null } {
  return l.listed ? { state: "on", action: "turnOff", changedAt: l.changedAt } : { state: "off", action: "turnOn", changedAt: l.changedAt };
}
