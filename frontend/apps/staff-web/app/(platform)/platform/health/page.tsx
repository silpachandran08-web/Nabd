"use client";

import { useCallback, useEffect, useState } from "react";
import styles from "../access/access.module.css";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import Link from "next/link";
import { platformApi, platformError, useOperatorAccess } from "../platformApi";

// PLT-060. Matches GET/POST /v1/platform/maintenance-windows (MaintenanceController).
type Win = { id: string; regions: string[]; tenantCount: number; startsAt: string; endsAt: string; reason: string; status: string };
const REGIONS = ["IN", "SA", "AE", "QA"];
const fmt = (iso: string) => new Date(iso).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });

export default function PlatformHealthPage() {
  const access = useOperatorAccess();
  const canSchedule = !!access.profile?.permissions?.includes("platform_health:edit"); // absent, not disabled
  const [rows, setRows] = useState<Win[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [regions, setRegions] = useState<string[]>([]);
  const [startsAt, setStartsAt] = useState("");
  const [endsAt, setEndsAt] = useState("");
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [done, setDone] = useState<string | null>(null);

  const load = useCallback(() => {
    platformApi.get<{ items: Win[] } | Win[]>("/platform/maintenance-windows")
      .then((r) => { setError(null); setRows(Array.isArray(r) ? r : r.items); })
      .catch((e) => setError(platformError(e, "Couldn't load maintenance windows.")));
  }, []);
  useEffect(load, [load]);

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    setFormError(null); setDone(null);
    if (!regions.length || !startsAt || !endsAt || !reason.trim()) { setFormError("Choose at least one region, the start and end, and a reason."); return; }
    setBusy(true);
    try {
      const r = await platformApi.post<{ windowId: string; notifiedTenants: number }>("/platform/maintenance-windows",
        { regions, startsAt: new Date(startsAt).toISOString(), endsAt: new Date(endsAt).toISOString(), reason: reason.trim() });
      setDone(`Scheduled. ${r.notifiedTenants} clinic(s) will be notified.`);
      setReason(""); setStartsAt(""); setEndsAt("");
      load();
    } catch (err) {
      setFormError(platformError(err, "Couldn't schedule the window."));
    } finally { setBusy(false); }
  }

  return (
    <main className={styles.page}>
      <div className={styles.header}>
        <h1 className={styles.title}>Platform health</h1>
        <p className={styles.subtitle}>Planned maintenance runs only at night in each clinic&apos;s time zone, with at least 24 hours&apos; notice. The server checks both rules.</p>
      </div>

      {/* PLT-051: the incident console link is absent without incidents:view */}
      {access.profile?.permissions?.includes("incidents:view") && (
        <p><Link href="/platform/incidents">Incident cases: regulator clocks, notification log and drills</Link></p>
      )}

      {canSchedule && (
        <form className={styles.formCard} onSubmit={submit}>
          <fieldset className={styles.field} style={{ border: 0, padding: 0 }}>
            <legend className={styles.label}>Regions</legend>
            {REGIONS.map((r) => (
              <label key={r} style={{ display: "inline-flex", alignItems: "center", gap: 8, minBlockSize: 44, marginInlineEnd: 16 }}>
                <input type="checkbox" checked={regions.includes(r)} onChange={(e) => setRegions(e.target.checked ? [...regions, r] : regions.filter((x) => x !== r))} /> {r}
              </label>
            ))}
          </fieldset>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="mw-start">Starts</label>
            <input id="mw-start" type="datetime-local" className={styles.input} value={startsAt} onChange={(e) => setStartsAt(e.target.value)} />
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="mw-end">Ends</label>
            <input id="mw-end" type="datetime-local" className={styles.input} value={endsAt} onChange={(e) => setEndsAt(e.target.value)} />
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="mw-reason">Reason</label>
            <input id="mw-reason" className={styles.input} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} required />
          </div>
          <button className={styles.submit} type="submit" disabled={busy}>{busy ? "Scheduling…" : "Schedule window"}</button>
          {formError && <div className={styles.formError} role="alert">{formError}</div>}
          {done && <div role="status">{done}</div>}
        </form>
      )}

      {error ? <ErrorState message={error} onRetry={() => { setRows(null); load(); }} retryLabel="Retry" />
        : rows === null ? <Skeleton rows={3} label="Loading maintenance windows" />
        : rows.length === 0 ? <EmptyState icon="info" title="No maintenance windows scheduled." />
        : (
          <div className={styles.tableWrap}><table className={styles.table}>
            <thead><tr><th scope="col">Starts</th><th scope="col">Ends</th><th scope="col">Regions</th><th scope="col">Clinics</th><th scope="col">Reason</th><th scope="col">Status</th></tr></thead>
            <tbody>{rows.map((w) => (
              <tr key={w.id}><td>{fmt(w.startsAt)}</td><td>{fmt(w.endsAt)}</td><td>{w.regions.join(", ")}</td><td>{w.tenantCount}</td><td>{w.reason}</td><td>{w.status}</td></tr>
            ))}</tbody>
          </table></div>
        )}
    </main>
  );
}
