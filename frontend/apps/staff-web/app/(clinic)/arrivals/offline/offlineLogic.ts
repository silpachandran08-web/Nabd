// ACC-034: the desk's offline outbox, as pure functions (no storage, no network) so they can be tested without a browser.
// The box is one record per clinic on this device: the operations not yet answered by the server, the provisional-token
// counter of the clinic day, and a small copy of today's bookings. offlineStore.ts seals it in IndexedDB; useOfflineDesk.ts runs it.

export type DeskAppointment = { id: string; patientId: string; patientName: string; doctorId: string; doctorName: string; startTime: string };
export type DeskDoctor = { id: string; name: string };
export type DeskCopy = { clinicDate: string; fetchedAt: string; appointments: DeskAppointment[]; doctors: DeskDoctor[] };

/** meta stays on the device (who the op was for, the slip's token); only opId, type, payload and clientTime are sent. */
export type OfflineOp = { opId: string; type: "check_in" | "status" | "register"; payload: Record<string, unknown>; clientTime: string; meta: { label: string; provisionalToken?: string } };
export type Outcome = {
  opId: string; outcome: "applied" | "duplicate" | "rejected"; realToken?: number | null; error?: string | null;
  /** Shown in the reconciliation panel: who it was for and the token the slip carried. */
  label: string; provisionalToken?: string | null; at: string; seen: boolean;
};
export type Outbox = { tenantId: string; deviceId: string; clinicDate: string; counter: number; ops: OfflineOp[]; outcomes: Outcome[]; copy: DeskCopy | null };

export type SyncResult = { opId: string; outcome: "applied" | "duplicate" | "rejected"; realToken?: number | null; error?: string | null };

export const MAX_BATCH = 200; // the server refuses a longer log
export const PROVISIONAL_RE = /^P-\d{2,4}$/;

export function newOutbox(tenantId: string, deviceId: string, clinicDate: string): Outbox {
  return { tenantId, deviceId, clinicDate, counter: 0, ops: [], outcomes: [], copy: null };
}

/** P-01, P-02 ...: a distinct namespace, so a provisional token can never be mistaken for a server token (a bare number). */
export const provisionalLabel = (n: number) => `P-${String(n).padStart(2, "0")}`;

/** The next provisional token of the clinic day. Returns the new box too: the counter moves in the same write as the op. */
export function nextProvisional(box: Outbox): { box: Outbox; token: string } {
  const counter = box.counter + 1;
  return { box: { ...box, counter }, token: provisionalLabel(counter) };
}

/** A new clinic day resets the counter and drops the cached bookings (the cache expires at the end of the clinic day).
 * Operations not yet synced are kept: they are the one thing that must never be lost. */
export function rollDay(box: Outbox, clinicDate: string): Outbox {
  return box.clinicDate === clinicDate ? box : { ...box, clinicDate, counter: 0, copy: null };
}

export const enqueue = (box: Outbox, op: OfflineOp): Outbox => ({ ...box, ops: [...box.ops, op] });

/** The log to send: every pending op, oldest first, at most MAX_BATCH. */
export const batchOf = (box: Outbox): OfflineOp[] => box.ops.slice(0, MAX_BATCH);

/** The wire form of an op (the device-only meta stays home). */
export const wireOp = ({ opId, type, payload, clientTime }: OfflineOp) => ({ opId, type, payload, clientTime });

/** A register op that was rejected leaves its check-in without a patient: the server answers that one "patient-not-registered".
 * So a rejected register op is itself shown (its reason is the useful one). */
export const isRejectedRegister = (op: OfflineOp, r: SyncResult) => op.type === "register" && r.outcome === "rejected";

/** The server answered: an op with a definite outcome leaves the queue and becomes a line of the reconciliation panel. */
export function applyResults(box: Outbox, results: SyncResult[], at: string): Outbox {
  const answered = new Map(results.map((r) => [r.opId, r]));
  const outcomes: Outcome[] = [];
  for (const op of box.ops) {
    const r = answered.get(op.opId);
    if (!r) continue;
    if (op.type === "register" && !isRejectedRegister(op, r)) continue; // plumbing unless it failed: then its reason is the useful line
    outcomes.push({ opId: op.opId, outcome: r.outcome, realToken: r.realToken ?? null, error: r.error ?? null, label: op.meta.label, provisionalToken: op.meta.provisionalToken ?? null, at, seen: false });
  }
  return { ...box, ops: box.ops.filter((o) => !answered.has(o.opId)), outcomes: [...box.outcomes, ...outcomes] };
}

/** Parked ops (a rejected op is kept as a line, never silently dropped) are cleared only by the person. */
export const dismissOutcomes = (box: Outbox): Outbox => ({ ...box, outcomes: [] });

export const hasWork = (box: Outbox) => box.ops.length > 0 || box.outcomes.length > 0;

/** Day-end wipe of the cached bookings (AC4): kept ops stay, sealed. */
export const isStaleCopy = (copy: DeskCopy | null, clinicDate: string) => !!copy && copy.clinicDate !== clinicDate;
