"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import styles from "./patients.module.css";
import { api, ApiError, intentKeys } from "../../lib/api";

type Task = { id: string; kind: string; patientId: string; patientName?: string; mrn?: string; createdAt?: string };

const KIND: Record<string, string> = {
  phone_reverify_locked: "Phone locked after 3 failed checks. Confirm the patient's number in person.",
  confirm_assisted_consent: "Confirm this member's consent at the next visit.",
};

/** COM-041: open desk alerts (a patient's phone is locked for re-verification). The caller renders this only with patients:edit; a 403 hides it. */
export default function DeskAlerts({ onOpen }: { onOpen: (id: string) => void }) {
  const [rows, setRows] = useState<Task[] | null>(null);
  const [failed, setFailed] = useState(false);
  const [denied, setDenied] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const keys = useRef(intentKeys());

  const load = useCallback(async () => {
    setFailed(false);
    try {
      const body = await api.get<unknown>("/patients/desk-tasks");
      setRows(Array.isArray(body) ? (body as Task[]) : []);
    } catch (e) {
      if (e instanceof ApiError && e.status === 403) setDenied(true);
      else setFailed(true);
    }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function done(id: string) {
    if (busy) return;
    setBusy(id); setErr(null);
    try {
      await api.post(`/patients/desk-tasks/${id}/done`, {}, { idempotencyKey: keys.current.get("done", { id }) });
      keys.current.done("done");
      await load();
    } catch {
      setErr("Couldn't mark the alert done. It is still open.");
    } finally { setBusy(null); }
  }

  if (denied) return null;
  return (
    <section className={styles.card} aria-label="Desk alerts" style={{ marginBlockEnd: "var(--nb-space-16)" }}>
      <div className={styles.section}>
        <div className={styles.sectionLabel}>Desk alerts</div>
        {failed ? <ErrorState message="Couldn't load desk alerts." onRetry={() => void load()} />
          : rows === null ? <Skeleton rows={2} label="Loading desk alerts" />
          : rows.length === 0 ? <EmptyState icon="check" title="No open desk alerts." />
          : rows.map((r) => (
            <div key={r.id} className={styles.allergyRow}>
              <span>
                <button type="button" className={styles.linkBtn} style={{ minBlockSize: 44 }} onClick={() => onOpen(r.patientId)}>{r.patientName ?? "Patient"}</button>
                {r.mrn ? ` · ${r.mrn}` : ""}{" "}
                <span className={styles.muted}>{KIND[r.kind] ?? r.kind}</span>
              </span>
              <button type="button" className={styles.secondaryBtn} style={{ minBlockSize: 44 }} disabled={busy === r.id} onClick={() => void done(r.id)}>
                {busy === r.id ? "Saving…" : "Mark done"}
              </button>
            </div>
          ))}
        {err && <div className={styles.errorInline} role="alert">{err}</div>}
      </div>
    </section>
  );
}
