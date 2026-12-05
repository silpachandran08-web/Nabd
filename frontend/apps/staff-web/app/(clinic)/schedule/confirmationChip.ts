import { tickOf } from "../patients/messageTicks.ts";

// COM-043: the reminder cascade state of a booking as the desk sees it (calendar cell and booking details). Pure (unit-tested).
export type ConfirmationState = "none" | "nudged" | "confirmed" | "unconfirmed_flagged";

export type Chip = { label: string; tone: "ok" | "warn" | "danger" };

const CHIPS: Record<string, Chip> = {
  confirmed: { label: "Confirmed by patient", tone: "ok" },
  nudged: { label: "Asked again to confirm", tone: "warn" },
  unconfirmed_flagged: { label: "Unconfirmed", tone: "danger" },
};

/** Only an appointment that has not arrived carries a chip; "none" (no answer needed yet) shows nothing. */
export function confirmationChip(state: string | null | undefined, status: string): Chip | null {
  if (status !== "scheduled" || !state) return null;
  return CHIPS[state] ?? null;
}

/** COM-006: the delivery tick of the latest reminder on a booking that has not arrived; nothing when no reminder was requested. */
export function reminderTick(status: string | null | undefined, apptStatus: string) {
  return apptStatus === "scheduled" && status ? tickOf(status) : null;
}

/** ACC-011: a token-session booking is a numbered place, not a time ("Token 7"); null for a normal slot. */
export function sessionTokenLabel(kind: string | null | undefined, n: number | null | undefined): string | null {
  return kind === "token" && n != null ? `Token ${n}` : null;
}
