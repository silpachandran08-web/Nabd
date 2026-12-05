"use client";

// ACC-034: the desk keeps checking patients in while the internet is down. Online it keeps a small copy of today's bookings
// and the roster; offline a check-in becomes a queued operation with a provisional token (P-07). On reconnect the log is posted
// to POST /v1/offline/sync, retried every RETRY_MS until the server answers, so it reconciles well inside a minute.
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import type { AppointmentPage, PatientDetailResponse } from "@nabd/api-client/generated";
import { api, ApiError } from "../../../lib/api";
import { can } from "../../../lib/permissions";
import { clinicToday } from "../../../lib/clinicTime";
import { getTenantId } from "../../../lib/session";
import { useOnline } from "../../../components/consult/note/useOnline";
import { applyResults, batchOf, dismissOutcomes, enqueue, isStaleCopy, newOutbox, nextProvisional, rollDay, wireOp,
  type DeskAppointment, type DeskCopy, type Outbox, type OfflineOp, type SyncResult } from "./offlineLogic";
import { readOutbox, writeOutbox } from "./offlineStore";

const RETRY_MS = 15_000;
const COPY_MS = 5 * 60_000;

export type WalkInInput = { name: string; phone: string; ageYears: number; gender: string; doctorId: string; complaint?: string };

/** Network-level failure (no answer at all), as opposed to the server refusing: only this one means "we are offline". */
const isNetworkError = (e: unknown) => !(e instanceof ApiError); // a timeout counts: no answer is no answer
type StaffOption = { id: string; name: string };

async function post(ops: OfflineOp[], deviceId: string): Promise<SyncResult[]> {
  try {
    return (await api.post<{ results: SyncResult[] }>("/offline/sync", { deviceId, ops: ops.map(wireOp) })).results;
  } catch (e) {
    // The same log was already applied (the answer was lost): the stored results are the answer.
    if (e instanceof ApiError && e.status === 409 && e.problem.code === "BATCH_ALREADY_APPLIED" && Array.isArray(e.problem.results)) return e.problem.results as SyncResult[];
    // One malformed op must not hold the rest: send them one by one, a refused op becomes a visible rejected line.
    if (e instanceof ApiError && e.status === 400 && ops.length > 1) {
      const out: SyncResult[] = [];
      for (const op of ops) out.push(...(await post([op], deviceId)));
      return out;
    }
    if (e instanceof ApiError && e.status === 400) return [{ opId: ops[0].opId, outcome: "rejected", error: "invalid-op" }];
    throw e;
  }
}

export function useOfflineDesk() {
  const qc = useQueryClient();
  const online = useOnline();
  const enabled = can("queue:create");
  const tenantId = getTenantId();
  const [box, setBox] = useState<Outbox | null>(null);
  const [unreadable, setUnreadable] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [unreachable, setUnreachable] = useState(false);
  const [syncError, setSyncError] = useState<string | null>(null);
  const boxRef = useRef<Outbox | null>(null);
  const writing = useRef<Promise<unknown>>(Promise.resolve());
  const flushing = useRef(false);

  const commit = useCallback((fn: (b: Outbox) => Outbox) => {
    const cur = boxRef.current;
    if (!cur) return null;
    const next = fn(cur);
    boxRef.current = next;
    setBox(next);
    writing.current = writing.current.then(() => writeOutbox(next)); // sealed, one write at a time, in order
    return next;
  }, []);

  useEffect(() => {
    if (!enabled || !tenantId) return;
    let cancelled = false;
    void readOutbox(tenantId).then((r) => {
      if (cancelled) return;
      if (r.state === "unreadable") { setUnreadable(true); return; }
      const today = clinicToday();
      const base = r.state === "ok" ? rollDay(r.box, today) : newOutbox(tenantId, crypto.randomUUID(), today);
      boxRef.current = base;
      setBox(base);
      if (r.state === "none" || base !== (r as { box?: Outbox }).box) writing.current = writing.current.then(() => writeOutbox(base));
    });
    return () => { cancelled = true; };
  }, [enabled, tenantId]);

  // The copy of today's bookings: refreshed while online, dropped when the clinic day ends.
  const refreshCopy = useCallback(async () => {
    if (!boxRef.current) return;
    try {
      const today = clinicToday();
      const [page, roster] = await Promise.all([
        api.get<AppointmentPage>(`/appointments?date=${today}&limit=100`),
        api.get<StaffOption[]>("/staff/roster").catch(() => [] as StaffOption[]),
      ]);
      const pending = (page.data ?? []).filter((a) => a.status === "scheduled");
      const canNames = can("patients:view");
      const appointments: DeskAppointment[] = await Promise.all(pending.map(async (a) => {
        const p = canNames && a.patientId ? await qc.ensureQueryData({ queryKey: ["patient", { id: a.patientId }], queryFn: () => api.get<PatientDetailResponse>(`/patients/${a.patientId}`), staleTime: 60_000 }).catch(() => null) : null;
        return { id: a.id ?? "", patientId: a.patientId ?? "", patientName: p?.name ?? "", doctorId: a.doctorId ?? "", doctorName: roster.find((d) => d.id === a.doctorId)?.name ?? "", startTime: a.startTime ?? "" };
      }));
      const copy: DeskCopy = { clinicDate: today, fetchedAt: new Date().toISOString(), appointments, doctors: roster.map((d) => ({ id: d.id, name: d.name })) };
      commit((b) => ({ ...rollDay(b, today), copy }));
      setUnreachable(false);
    } catch (e) {
      if (isNetworkError(e)) setUnreachable(true);
    }
  }, [qc, commit]);

  useEffect(() => {
    if (!box || !online) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- refreshCopy is the sync with the server; it sets state when the answer lands
    void refreshCopy();
    const id = setInterval(() => void refreshCopy(), COPY_MS);
    return () => clearInterval(id);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- re-armed only when the box first loads or the link returns
  }, [!!box, online, refreshCopy]);

  const flush = useCallback(async () => {
    const cur = boxRef.current;
    if (!cur || cur.ops.length === 0 || flushing.current) return;
    flushing.current = true;
    setSyncing(true);
    try {
      const results = await post(batchOf(cur), cur.deviceId);
      commit((b) => applyResults(b, results, new Date().toISOString()));
      setSyncError(null);
      setUnreachable(false);
    } catch (e) {
      if (isNetworkError(e)) setUnreachable(true);
      setSyncError(e instanceof ApiError ? e.message : "network");
    } finally {
      flushing.current = false;
      setSyncing(false);
    }
  }, [commit]);

  const pending = box?.ops.length ?? 0;
  useEffect(() => {
    if (!online || pending === 0) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- flush() is the sync with the server; it sets state when the answer lands
    void flush();
    const id = setInterval(() => void flush(), RETRY_MS);
    return () => clearInterval(id);
  }, [online, pending, flush]);

  const stamp = (b: Outbox) => ({ box: b, at: new Date().toISOString() });

  /** Check in a booked patient: a provisional token now, the real one after sync. Returns the token for the slip. */
  const checkInBooked = useCallback((a: DeskAppointment): string | null => {
    const cur = boxRef.current;
    if (!cur) return null;
    const { box: b1, token } = nextProvisional(rollDay(cur, clinicToday()));
    const { at } = stamp(b1);
    commit(() => enqueue(b1, { opId: crypto.randomUUID(), type: "check_in", clientTime: at, meta: { label: a.patientName, provisionalToken: token },
      payload: { patientId: a.patientId, doctorId: a.doctorId, appointmentId: a.id, provisionalToken: token } }));
    return token;
  }, [commit]);

  /** Register a new adult walk-in and check them in: two ops, the second naming the first. */
  const checkInWalkIn = useCallback((w: WalkInInput): string | null => {
    const cur = boxRef.current;
    if (!cur) return null;
    const { box: b1, token } = nextProvisional(rollDay(cur, clinicToday()));
    const at = new Date().toISOString();
    const regId = crypto.randomUUID();
    const reg: OfflineOp = { opId: regId, type: "register", clientTime: at, meta: { label: w.name }, payload: { name: w.name.trim(), phone: w.phone.trim(), ageYears: w.ageYears, gender: w.gender } };
    const chk: OfflineOp = { opId: crypto.randomUUID(), type: "check_in", clientTime: at, meta: { label: w.name, provisionalToken: token },
      payload: { patientRef: regId, doctorId: w.doctorId, provisionalToken: token, ...(w.complaint?.trim() ? { presentingComplaint: w.complaint.trim() } : {}) } };
    commit(() => enqueue(enqueue(b1, reg), chk));
    return token;
  }, [commit]);

  const dismiss = useCallback(() => { commit(dismissOutcomes); }, [commit]);

  const copy = box && !isStaleCopy(box.copy, clinicToday()) ? box.copy : null;
  const queuedAppointmentIds = useMemo(() => new Set((box?.ops ?? []).map((o) => String(o.payload.appointmentId ?? "")).filter(Boolean)), [box]);
  return {
    enabled: enabled && !!tenantId, ready: !!box, unreadable,
    /** Browser says offline, or the last call to the server got no answer at all. */
    offline: !online || unreachable, online,
    pending, syncing, syncError, outcomes: box?.outcomes ?? [], copy, queuedAppointmentIds,
    checkInBooked, checkInWalkIn, flush, dismiss,
  };
}
