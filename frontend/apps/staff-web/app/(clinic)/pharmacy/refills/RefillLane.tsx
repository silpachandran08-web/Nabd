"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import { api, errorText, reasonText } from "../../../lib/api";
import { usePermissions } from "../../../lib/usePermissions";
import { ACTION_LABEL, inLane, LANES, nextAction, type RefillRequest } from "./refillLane";
import s from "./refills.module.css";

/** PHL-015: patients' "Refill please" requests in three lanes. The buttons need pharmacy:dispense (absent without it); the server refuses
 * packing a restricted class until a pharmacist approves, and a packed refill sends the patient the ready-for-pickup message once. */
export default function RefillLane() {
  const { can } = usePermissions();
  const [items, setItems] = useState<RefillRequest[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const seq = useRef(0);

  const load = useCallback(async () => {
    const my = ++seq.current;
    try {
      const rs = await api.get<RefillRequest[]>("/pharmacy/refill-requests");
      if (my !== seq.current) return; // a newer load answered first
      setItems(rs);
      setError(null);
    } catch (e) {
      if (my === seq.current) setError(errorText(e, "Couldn't load the refill requests."));
    }
  }, []);

  useEffect(() => { void load(); }, [load]); // eslint-disable-line react-hooks/set-state-in-effect

  async function act(r: RefillRequest) {
    const action = nextAction(r);
    if (!action || busyId) return;
    setBusyId(r.id);
    setActionError(null);
    try {
      await api.post(`/pharmacy/refill-requests/${r.id}/${action}`, {});
      await load();
    } catch (e) {
      setActionError(reasonText(e, "Couldn't update this refill. Try again."));
    } finally {
      setBusyId(null);
    }
  }

  if (error) return <ErrorState message={error} onRetry={() => void load()} />;
  if (!items) return <Skeleton rows={4} label="Loading refill requests" />;
  const open = LANES.some((l) => inLane(items, l.status).length > 0);
  if (!open) return <EmptyState icon="inbox" title="No refill requests" hint="When a patient taps Refill please on a reminder, the request appears here." />;

  return (
    <>
      {actionError && <p className={s.err} role="alert">{actionError}</p>}
      <div className={s.lanes}>
        {LANES.map((lane) => (
          <section key={lane.status} className={s.lane} aria-label={lane.title}>
            <h2 className={s.laneTitle}>{lane.title} ({inLane(items, lane.status).length})</h2>
            <ul className={s.list}>
              {inLane(items, lane.status).map((r) => {
                const action = can("pharmacy:dispense") ? nextAction(r) : null;
                return (
                  <li key={r.id} className={s.card}>
                    <strong>{r.patientName || "Patient"}</strong>
                    <span className={s.meta}>Refill due {r.dueOn}{r.selfServe ? "" : " · needs pharmacist approval"}</span>
                    {action && <div><button type="button" className={s.btn} disabled={busyId !== null} onClick={() => void act(r)}>{busyId === r.id ? "Saving…" : ACTION_LABEL[action]}</button></div>}
                  </li>
                );
              })}
            </ul>
          </section>
        ))}
      </div>
    </>
  );
}
