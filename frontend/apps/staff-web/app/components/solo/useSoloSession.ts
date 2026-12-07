"use client";

import { useCallback, useEffect, useState } from "react";
import { api, errorText } from "../../lib/api";
import { getStaffId } from "../../lib/session";
import type { SessionState } from "../../lib/doctorSession";

/** ACC-024 solo.today: the solo doctor's own session state, to Pause (emergency) and Resume from the bottom bar. A pause tells the booked patients a neutral notice; the reason never leaves Core. */
export function useSoloSession(enabled: boolean) {
  const [state, setState] = useState<SessionState | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const id = enabled ? getStaffId() : null;
  const load = useCallback(async () => {
    if (!id) return;
    try { setState((await api.get<{ state: SessionState }>(`/doctors/${id}/session`)).state); setError(null); } catch { setError("Couldn't load your session status."); }
  }, [id]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);
  const act = async (action: "pause" | "resume") => {
    if (!id || busy) return;
    setBusy(true); setError(null);
    try { setState((await api.post<{ state: SessionState }>(`/doctors/${id}/session/${action}`, action === "pause" ? { reasonCode: "emergency" } : {})).state); }
    catch (e) { setError(errorText(e, action === "pause" ? "Couldn't pause the queue. Try again." : "Couldn't resume the queue. Try again.")); }
    finally { setBusy(false); }
  };
  return { state, busy, error, pause: () => act("pause"), resume: () => act("resume") };
}
