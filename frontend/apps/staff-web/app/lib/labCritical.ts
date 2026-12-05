// PHL-050: critical-value alerts: shapes and the pure rules (unit-tested in tests/unit/s29-phl050-critical.test.mjs).
// The server owns the chain and the 15-minute clock; the screen only shows it and sends the acknowledgement and the call log.

export type AlertStep = { step: number; targetKind: string; channel: string; delayMinutes: number; outcome: string; at: string };
export type AlertCall = { id: string; calledName: string; outcome: string; readBack: boolean; note?: string | null; loggedAt: string };
export type CriticalAlert = {
  id: string; resultId: string; orderId: string; patientId: string; orderingDoctorId?: string | null; status: string; step: number;
  raisedAt: string; ackDeadline: string; nextStepAt?: string | null; testName?: string | null; value?: string | null; unit?: string | null; flag?: string | null;
  steps: AlertStep[]; calls: AlertCall[];
};

const TARGET: Record<string, string> = { ordering_doctor: "Ordering doctor", duty_doctor: "Duty doctor", owner: "Clinic owner", lab_manager: "Lab manager: phone and log the call" };
const CHANNEL: Record<string, string> = { in_app: "in the app", whatsapp: "WhatsApp/SMS" };

export const stepLabel = (s: AlertStep): string => `${s.delayMinutes} min: ${TARGET[s.targetKind] ?? s.targetKind}, ${CHANNEL[s.channel] ?? s.channel}`;

/** mm:ss left until the acknowledgement deadline; "overdue mm:ss" after it. */
export function countdown(deadline: string, now: number): string {
  const ms = Date.parse(deadline) - now;
  const s = Math.floor(Math.abs(ms) / 1000);
  const t = `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
  return ms >= 0 ? t : `overdue ${t}`;
}

/** The alerts the global banner shows this person: their own orders, and for an owner the ones that reached the duty-doctor step (3). */
export const forMe = (alerts: CriticalAlert[], staffId: string | null, owner: boolean): CriticalAlert[] =>
  alerts.filter((a) => a.status === "open" && ((staffId != null && a.orderingDoctorId === staffId) || (owner && a.step >= 3)));

/** Why an acknowledgement or call cannot be sent yet, or null. */
export const ackProblem = (action: string): string | null => (action.trim() ? null : "Say what action was taken.");
export const callProblem = (name: string): string | null => (name.trim() ? null : "Enter the name of the person you reached or tried.");

export const ackBody = (action: string) => ({ action: action.trim() });
export const callBody = (name: string, outcome: string, readBack: boolean, note: string) =>
  ({ calledName: name.trim(), outcome, readBack, ...(note.trim() ? { note: note.trim() } : {}) });

/** The last step (the lab manager's phone call) has run, so the call log is what closes the alert. */
export const callDue = (a: CriticalAlert): boolean => a.status === "open" && a.steps.length > 0 && a.steps.every((s) => s.outcome !== "pending");

export const refusal = (status: number, type?: string): string | null =>
  status === 409 && !!type?.endsWith("already-acknowledged") ? "Someone else already acknowledged this alert." : null;
