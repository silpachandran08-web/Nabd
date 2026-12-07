// CLN-028: the small "Shared to ABHA" line on the Rx output card. The server sends null when the prescription was never offered to ABHA
// (no ABHA, ABDM off, no consent at queueing): then nothing is shown. An unknown value shows nothing either (never a wrong claim of sharing).
const KEYS = { queued: "abhaShareQueued", shared: "abhaShareShared", not_shared: "abhaShareNotShared" } as const;

export function abhaShareKey(state: unknown): (typeof KEYS)[keyof typeof KEYS] | null {
  return typeof state === "string" && Object.hasOwn(KEYS, state) ? KEYS[state as keyof typeof KEYS] : null;
}
