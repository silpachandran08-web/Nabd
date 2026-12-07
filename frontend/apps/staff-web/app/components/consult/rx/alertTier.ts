// CLN-033: which warning interrupts. Only a warning the server tiered "interruptive" (and that is still open) opens the modal;
// every other tier stays inline. The tier is the server's word: a warning without one (an older server) is never interruptive,
// and it still blocks signing exactly as before because requiresDecision / resolved are unchanged.
import type { PrescriptionItem, RxReasonOption, RxWarning } from "../shared";

/** CLN-060: a tele-Rx hard stop. Not a decision to record: nothing overrides it and signing is refused until the line is removed. */
export const isHardStop = (w: Pick<RxWarning, "tier">): boolean => w.tier === "hard_stop";

export const isInterruptive = (w: Pick<RxWarning, "tier" | "requiresDecision" | "resolved">): boolean =>
  w.tier === "interruptive" && w.requiresDecision && !w.resolved;

/** The warning the modal shows now: the first open interruptive one, in line order, that the doctor has not dismissed.
 * Dismissed warnings stay open and keep blocking sign; their inline card is still there. */
export function nextInterruptive(items: PrescriptionItem[], dismissed: ReadonlySet<string>): { index: number; warning: RxWarning } | null {
  for (let index = 0; index < items.length; index++) {
    const warning = (items[index].warnings ?? []).find((w) => isInterruptive(w) && !dismissed.has(dismissKey(index, w)));
    if (warning) return { index, warning };
  }
  return null;
}

export const dismissKey = (index: number, w: Pick<RxWarning, "kind" | "matched" | "warningKey">): string => `${index}|${w.warningKey ?? `${w.kind}:${w.matched}`}`;

/** Keyboard 1..N picks the Nth reason (N up to 9); anything else picks nothing. */
export function reasonForKey(options: RxReasonOption[], key: string): RxReasonOption | null {
  if (!/^[1-9]$/.test(key)) return null;
  return options[Number(key) - 1] ?? null;
}

/** The server's own words for an interruptive warning's explanation: mechanism, advice, source (any may be absent). */
export const whyLines = (w: RxWarning): { id: "mechanism" | "management" | "source"; text: string }[] => [
  { id: "mechanism" as const, text: w.mechanism ?? "" },
  { id: "management" as const, text: w.management ?? "" },
  { id: "source" as const, text: [w.source, w.sourceRef].filter(Boolean).join(" · ") },
].filter((l) => l.text !== "");
