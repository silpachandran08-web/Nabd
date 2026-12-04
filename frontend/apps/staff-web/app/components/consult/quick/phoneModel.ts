// CLN-009: phone consult, pure rules (no React, no clinical content: arithmetic on what the doctor entered, as rxPadLogic does).
import { durationDays, parseSig, SIG_STEPS, type SigSlots } from "@nabd/domain";

export const PHONE_MAX_WIDTH = 430;
export const PHONE_TABS = ["note", "rx", "done"] as const;
export type PhoneTab = (typeof PHONE_TABS)[number];

/** One tap on a dose stepper: the next/previous value of the picker's own list (0, ½, 1, 1½, 2, 3, 4), clamped. A blank slot counts as 0. */
export function stepSlot(value: string, dir: 1 | -1): string {
  const at = Math.max(0, (SIG_STEPS as readonly string[]).indexOf(value || "0"));
  return SIG_STEPS[Math.min(SIG_STEPS.length - 1, Math.max(0, at + dir))];
}

/** The slots a stepper tap on slot `i` leaves behind; blank siblings become 0 so the pattern is complete (and the quantity can be suggested). */
export function stepSig(item: { sigPattern?: string | null }, partial: SigSlots, i: number, dir: 1 | -1): SigSlots {
  const base = parseSig(item.sigPattern) ?? partial;
  const next = base.map((v) => v || "0") as SigSlots;
  next[i] = stepSlot(next[i], dir);
  return next;
}

export const MAX_DAYS = 365;
/** Duration stepper: +-1 day on text the pad already understands ("5 days", "2 weeks" -> 15 / 13 days). Free text it does not understand starts at 1 day. */
export function stepDuration(text: string | null | undefined, dir: 1 | -1, dayUnit = "days"): string {
  const days = Math.min(MAX_DAYS, Math.max(1, (durationDays(text) ?? (dir > 0 ? 0 : 2)) + dir));
  return `${days} ${days === 1 ? dayUnit.replace(/s$/, "") : dayUnit}`;
}

/** Taps for the story's routine follow-up on a phone (AC1), no typing: Note tab 2 complaint chips + 1 diagnosis chip, Rx tab 1 set chip +
 * 1 dose stepper + Review and sign + Sign prescription, Done. The timed < 90 s / < 30 s targets need a browser run (NOT MET here). */
export const PHONE_ROUTINE_TAPS = ["tab:note", "complaint", "complaint", "diagnosis", "tab:rx", "rxSet", "stepper", "reviewAndSign", "signPrescription", "done"] as const;
/** Repeat last on a stable chronic patient (AC2): Rx tab, Repeat last, Repeat (preview), Review and sign, Sign prescription, Done. */
export const PHONE_REPEAT_TAPS = ["tab:rx", "repeatLast", "repeat", "reviewAndSign", "signPrescription", "done"] as const;
