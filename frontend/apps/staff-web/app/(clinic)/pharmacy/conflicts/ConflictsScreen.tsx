"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import Dialog from "../../../components/ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import { api, errorText, reasonText } from "../../../lib/api";
import { useLiveRefresh } from "../../../lib/live";
import { usePolling } from "../../../lib/usePolling";
import {
  ACTION_LABEL, DEFAULT_RESOLUTION, RESOLUTION_LABEL, summary, TYPE_LABEL,
  type Resolution, type SyncConflict, type SyncConflictPage,
} from "../../../lib/syncConflicts";
import s from "./conflicts.module.css";

const RESOURCE = "pharmacy-sync";
const when = (iso: string) => new Date(iso).toLocaleString();

/** PHL-037: the review inbox of offline-sync conflicts. Live on the SSE topic pharmacy.sync (a delta refetches; it carries ids, type and
 * severity only), polling every 15 s while there is no stream. The count is the server's openCount. Resolving needs a resolution and a note. */
export default function ConflictsScreen() {
  const [tab, setTab] = useState<"open" | "resolved">("open");
  const [items, setItems] = useState<SyncConflict[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [openCount, setOpenCount] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [more, setMore] = useState(false);
  const [target, setTarget] = useState<SyncConflict | null>(null);
  const seq = useRef(0);

  const load = useCallback(async (append = false, cursor: string | null = null) => {
    const my = ++seq.current;
    if (append) setMore(true);
    try {
      const p = await api.get<SyncConflictPage>(`/pharmacy/sync/conflicts?status=${tab}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`);
      if (my !== seq.current) return; // a newer load answered first
      setItems((prev) => (append && prev ? [...prev, ...p.items] : p.items));
      setNext(p.nextCursor);
      setOpenCount(p.openCount);
      setError(null);
    } catch (e) {
      if (my === seq.current) setError(errorText(e, "Couldn't load the sync conflicts."));
    } finally { setMore(false); }
  }, [tab]);

  useEffect(() => { setItems(null); void load(); }, [load]); // eslint-disable-line react-hooks/set-state-in-effect
  useLiveRefresh([RESOURCE], () => load());
  usePolling(() => load(), 15000);

  return (
    <>
      <div className={s.bar} role="tablist" aria-label="Conflict status">
        <button type="button" role="tab" aria-selected={tab === "open"} className={`${s.btn} ${tab === "open" ? s.btnPrimary : ""}`} onClick={() => setTab("open")}>
          Open ({openCount})
        </button>
        <button type="button" role="tab" aria-selected={tab === "resolved"} className={`${s.btn} ${tab === "resolved" ? s.btnPrimary : ""}`} onClick={() => setTab("resolved")}>
          Resolved
        </button>
        <span className={s.count} aria-live="polite">{openCount === 0 ? "Nothing waiting for review" : `${openCount} waiting for review`}</span>
      </div>
      {!items && !error && <Skeleton rows={4} label="Loading sync conflicts" />}
      {error && <ErrorState message={error} onRetry={() => void load()} />}
      {items && items.length === 0 && !error && (
        <EmptyState icon="inbox" title={tab === "open" ? "No open conflicts" : "No resolved conflicts yet"}
          hint={tab === "open" ? "Bills made offline match the server. Conflicts appear here as soon as a counter device syncs." : undefined} />
      )}
      {items && items.length > 0 && (
        <>
          <ul className={s.list}>
            {items.map((c) => (
              <li key={c.id} className={`${s.card} ${s[`sev_${c.severity}`]}`}>
                <div className={s.head}>
                  <span className={s.title}>{TYPE_LABEL[c.type]} <span className={s.meta}>({c.severity} priority) · invoice {c.invoiceNumber}</span></span>
                  <span className={s.meta}>{when(c.raisedAt)}</span>
                </div>
                <div>{summary(c)}</div>
                {c.status === "open" ? (
                  <>
                    <div className={s.action}>Suggested: {ACTION_LABEL[c.suggestedAction] ?? c.suggestedAction}</div>
                    {c.dueAt && <div className={c.overdue ? s.overdue : s.meta}>{c.overdue ? "Attestation overdue since " : "Attest by "}{when(c.dueAt)}</div>}
                    <div><button type="button" className={`${s.btn} ${s.btnPrimary}`} onClick={() => setTarget(c)}>Resolve</button></div>
                  </>
                ) : (
                  <div className={s.done}>{c.resolution ? RESOLUTION_LABEL[c.resolution] : "Resolved"}{c.resolvedAt ? ` · ${when(c.resolvedAt)}` : ""}{c.resolutionNote ? ` · ${c.resolutionNote}` : ""}</div>
                )}
              </li>
            ))}
          </ul>
          {next && <p><button type="button" className={s.btn} disabled={more} onClick={() => void load(true, next)}>{more ? "Loading…" : "Load more"}</button></p>}
        </>
      )}
      {target && <ResolveDialog conflict={target} onClose={() => setTarget(null)} onDone={() => { setTarget(null); void load(); }} />}
    </>
  );
}

function ResolveDialog({ conflict, onClose, onDone }: { conflict: SyncConflict; onClose: () => void; onDone: () => void }) {
  const [resolution, setResolution] = useState<Resolution>(DEFAULT_RESOLUTION[conflict.suggestedAction] ?? "acknowledged");
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const valid = note.trim().length >= 3;

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    if (!valid || busy) return;
    setBusy(true); setErr(null);
    try {
      await api.post(`/pharmacy/sync/conflicts/${conflict.id}/resolve`, { resolution, note: note.trim() });
      onDone();
    } catch (x) {
      setErr(reasonText(x, "Couldn't resolve this conflict. Try again."));
      setBusy(false);
    }
  }

  return (
    <Dialog title={`Resolve: ${TYPE_LABEL[conflict.type]}`} onClose={onClose}>
      <form className={s.form} onSubmit={submit}>
        <div>{summary(conflict)}</div>
        <div className={s.meta}>Suggested: {ACTION_LABEL[conflict.suggestedAction] ?? conflict.suggestedAction}. The paid bill is not changed.</div>
        <label>Resolution
          <select className={s.input} value={resolution} onChange={(e) => setResolution(e.target.value as Resolution)}>
            {(Object.keys(RESOLUTION_LABEL) as Resolution[]).map((r) => <option key={r} value={r}>{RESOLUTION_LABEL[r]}</option>)}
          </select>
        </label>
        <label>Note (required, no patient details)
          <textarea className={s.input} rows={3} maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} />
        </label>
        {err && <p className={s.err} role="alert">{err}</p>}
        <div className={s.bar}>
          <button type="submit" className={`${s.btn} ${s.btnPrimary}`} disabled={!valid || busy}>{busy ? "Saving…" : "Resolve"}</button>
          <button type="button" className={s.btn} onClick={onClose}>Cancel</button>
        </div>
      </form>
    </Dialog>
  );
}
