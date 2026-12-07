"use client";

import { useCallback, useEffect, useState } from "react";
import styles from "../access/access.module.css";
import cs from "./incidents.module.css";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import { platformApi, platformError, useOperatorAccess } from "../platformApi";
import { CLOCK_LABEL, NOTIFY_OPTIONS, SEVERITIES, canClose, clockState, countdown, worstClock, type IncidentClock } from "../../../lib/incidents";

// PLT-051. Matches GET/POST /v1/platform/incidents[/{id}[/notifications|contain|notes|close]] (IncidentController).
type Summary = { id: string; region: string; severity: string; category: string; status: string; drill: boolean; detectedAt: string; affectedTenantCount: number; clocks: IncidentClock[] };
type Ev = { id: number; at: string; kind: string; detail: Record<string, unknown> };
type Detail = Summary & { summary: string; source: string; affectedTenantIds: string[]; affectedRecordsEstimate: number | null; rootCause: string | null; closedAt: string | null; timeline: Ev[] };
const fmt = (iso: string) => new Date(iso).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });

function Clocks({ detectedAt, clocks, now }: { detectedAt: string; clocks: IncidentClock[]; now: number }) {
  if (!clocks.length) return <span className={cs.warn}>No regulator clock for this market yet</span>;
  return (
    <span className={cs.clocks}>
      {clocks.map((c) => {
        const st = clockState(detectedAt, c, now);
        return <span key={c.key} className={`${cs.chip} ${cs[st]}`}>{CLOCK_LABEL[c.key]}: {countdown(st, c.dueAt, now)}</span>;
      })}
    </span>
  );
}

export default function IncidentsPage() {
  const access = useOperatorAccess();
  const perms = access.profile?.permissions;
  const canManage = !!perms?.includes("incidents:manage"); // absent, not disabled
  const closable = canClose(perms, access.profile?.role);
  const [rows, setRows] = useState<Summary[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const [sel, setSel] = useState<Detail | null>(null);
  const [selError, setSelError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  // open form
  const [severity, setSeverity] = useState<string>("high");
  const [category, setCategory] = useState("data_exposure");
  const [detectedAt, setDetectedAt] = useState("");
  const [summary, setSummary] = useState("");
  const [region, setRegion] = useState("IN");
  const [tenants, setTenants] = useState("");
  const [drill, setDrill] = useState(false);
  // detail forms
  const [note, setNote] = useState("");
  const [notify, setNotify] = useState<string>(NOTIFY_OPTIONS[0].templateId);
  const [rootCause, setRootCause] = useState("");
  const [actions, setActions] = useState("");

  useEffect(() => { const t = setInterval(() => setNow(Date.now()), 30_000); return () => clearInterval(t); }, []);
  const load = useCallback(() => {
    platformApi.get<Summary[]>("/platform/incidents").then((r) => { setError(null); setRows(r); }).catch((e) => setError(platformError(e, "Couldn't load incident cases.")));
  }, []);
  useEffect(load, [load]);
  const open = useCallback((id: string) => {
    setSelError(null);
    platformApi.get<Detail>(`/platform/incidents/${id}`).then(setSel).catch((e) => setSelError(platformError(e, "Couldn't load this case.")));
  }, []);

  async function run(fn: () => Promise<unknown>, ok: string, after?: () => void) {
    setBusy(true); setFormError(null); setMsg(null);
    try { await fn(); setMsg(ok); after?.(); load(); if (sel) open(sel.id); } catch (e) { setFormError(platformError(e, "That didn't work.")); } finally { setBusy(false); }
  }

  const submitOpen = (e: React.FormEvent) => {
    e.preventDefault();
    if (!detectedAt || !summary.trim()) { setFormError("Give the detection time and a short summary (no patient details)."); return; }
    const ids = tenants.split(/[\s,]+/).filter(Boolean);
    void run(() => platformApi.post("/platform/incidents", { severity, category, detectedAt: new Date(detectedAt).toISOString(), summary: summary.trim(), drill,
      ...(ids.length ? { affectedTenantIds: ids } : { region }) }), drill ? "Drill case opened. Nothing will be sent to a regulator." : "Case opened. The DPO has been paged.", () => { setSummary(""); setTenants(""); });
  };

  return (
    <main className={styles.page}>
      <div className={styles.header}>
        <h1 className={styles.title}>Incident cases</h1>
        <p className={styles.subtitle}>Regulator clocks start at detection: CERT-In within 6 hours, the Data Protection Board within 72 hours. Never put patient details in a case.</p>
      </div>

      {canManage && (
        <form className={styles.formCard} onSubmit={submitOpen}>
          <div className={styles.field}><label className={styles.label} htmlFor="ic-sev">Severity</label>
            <select id="ic-sev" className={styles.select} value={severity} onChange={(e) => setSeverity(e.target.value)}>{SEVERITIES.map((s) => <option key={s} value={s}>{s}</option>)}</select></div>
          <div className={styles.field}><label className={styles.label} htmlFor="ic-cat">Category</label>
            <input id="ic-cat" className={styles.input} value={category} pattern="[a-z][a-z0-9_]{2,39}" onChange={(e) => setCategory(e.target.value)} required /></div>
          <div className={styles.field}><label className={styles.label} htmlFor="ic-det">Detected at</label>
            <input id="ic-det" type="datetime-local" className={styles.input} value={detectedAt} onChange={(e) => setDetectedAt(e.target.value)} required /></div>
          <div className={styles.field}><label className={styles.label} htmlFor="ic-ten">Affected clinic ids (comma separated)</label>
            <input id="ic-ten" className={styles.input} value={tenants} onChange={(e) => setTenants(e.target.value)} /></div>
          {!tenants.trim() && (
            <div className={styles.field}><label className={styles.label} htmlFor="ic-reg">Region</label>
              <select id="ic-reg" className={styles.select} value={region} onChange={(e) => setRegion(e.target.value)}>{["IN", "SA", "AE", "QA"].map((r) => <option key={r}>{r}</option>)}</select></div>
          )}
          <div className={styles.field}><label className={styles.label} htmlFor="ic-sum">Summary</label>
            <input id="ic-sum" className={styles.input} maxLength={1000} value={summary} onChange={(e) => setSummary(e.target.value)} required /></div>
          <label style={{ display: "inline-flex", alignItems: "center", gap: 8, minBlockSize: 44 }}><input type="checkbox" checked={drill} onChange={(e) => setDrill(e.target.checked)} /> Drill (game day)</label>
          <button className={styles.submit} type="submit" disabled={busy}>{busy ? "Opening…" : "Open case"}</button>
        </form>
      )}
      {formError && <div className={styles.formError} role="alert">{formError}</div>}
      {msg && <div role="status">{msg}</div>}

      {error ? <ErrorState message={error} onRetry={() => { setRows(null); load(); }} retryLabel="Retry" />
        : rows === null ? <Skeleton rows={3} label="Loading incident cases" />
        : rows.length === 0 ? <EmptyState icon="info" title="No incident cases." />
        : (
          <div className={styles.tableWrap}><table className={styles.table}>
            <thead><tr><th scope="col">Detected</th><th scope="col">Severity</th><th scope="col">Category</th><th scope="col">Status</th><th scope="col">Clinics</th><th scope="col">Most urgent clock</th></tr></thead>
            <tbody>{rows.map((c) => {
              const w = worstClock(c.clocks.map((k) => ({ ...k, state: clockState(c.detectedAt, k, now) })));
              return (
                <tr key={c.id} className={cs.row}>
                  <td><button type="button" className={cs.rowBtn} onClick={() => open(c.id)}>{fmt(c.detectedAt)}{c.drill ? " (drill)" : ""}</button></td>
                  <td>{c.severity}</td><td>{c.category}</td><td>{c.status}</td><td>{c.affectedTenantCount}</td>
                  <td>{w ? <span className={`${cs.chip} ${cs[w.state]}`}>{CLOCK_LABEL[w.key]}: {countdown(w.state, w.dueAt, now)}</span> : "n/a"}</td>
                </tr>
              );
            })}</tbody>
          </table></div>
        )}

      {selError && <ErrorState message={selError} />}
      {sel && (
        <section className={cs.detail} aria-label="Case detail">
          <h2 className={styles.title}>{sel.category} ({sel.severity}){sel.drill ? " - DRILL" : ""}</h2>
          <p>{sel.summary}</p>
          <Clocks detectedAt={sel.detectedAt} clocks={sel.clocks} now={now} />
          <p className={cs.warn}>Status {sel.status}. {sel.affectedTenantIds.length} clinic(s){sel.affectedRecordsEstimate != null ? `, about ${sel.affectedRecordsEstimate} records` : ""}.{sel.rootCause ? ` Root cause: ${sel.rootCause}` : ""}</p>
          <h3>Timeline and notification log</h3>
          <ul className={cs.timeline}>{sel.timeline.map((e) => (
            <li key={e.id}><strong>{fmt(e.at)}</strong> {e.kind}{" "}
              {e.kind === "notification" ? `${String(e.detail.recipientType)} via ${String(e.detail.channel)} (${String(e.detail.templateId)} v${String(e.detail.templateVersion)}, ${String(e.detail.mode)})`
                : e.kind === "note" ? String(e.detail.text ?? "") : e.kind === "page" ? `DPO paged (${String(e.detail.sent)} of ${String(e.detail.recipients)})` : String(e.detail.status ?? "")}</li>
          ))}</ul>
          {canManage && sel.status !== "closed" && (
            <div className={cs.actions}>
              <div className={styles.field}><label className={styles.label} htmlFor="ic-note">Note (no patient details)</label>
                <input id="ic-note" className={styles.input} maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} /></div>
              <button className={styles.submit} type="button" disabled={busy || !note.trim()} onClick={() => void run(() => platformApi.post(`/platform/incidents/${sel.id}/notes`, { text: note.trim() }), "Note added.", () => setNote(""))}>Add note</button>
              {sel.status === "open" && <button className={styles.submit} type="button" disabled={busy} onClick={() => void run(() => platformApi.post(`/platform/incidents/${sel.id}/contain`, {}), "Marked contained.")}>Mark contained</button>}
              <div className={styles.field}><label className={styles.label} htmlFor="ic-not">Log a notification</label>
                <select id="ic-not" className={styles.select} value={notify} onChange={(e) => setNotify(e.target.value)}>{NOTIFY_OPTIONS.map((o) => <option key={o.templateId} value={o.templateId}>{o.label}</option>)}</select></div>
              <button className={styles.submit} type="button" disabled={busy} onClick={() => {
                const o = NOTIFY_OPTIONS.find((x) => x.templateId === notify)!;
                void run(() => platformApi.post(`/platform/incidents/${sel.id}/notifications`, { recipientType: o.recipientType, channel: o.channel, templateId: o.templateId }),
                  sel.drill ? "Logged as a drill: nothing was sent." : "Notification logged.");
              }}>Log notification</button>
            </div>
          )}
          {closable && sel.status !== "closed" && (
            <div className={cs.actions}>
              <div className={styles.field}><label className={styles.label} htmlFor="ic-rc">Root cause</label>
                <input id="ic-rc" className={styles.input} maxLength={2000} value={rootCause} onChange={(e) => setRootCause(e.target.value)} /></div>
              <div className={styles.field}><label className={styles.label} htmlFor="ic-act">Actions (one per line)</label>
                <textarea id="ic-act" className={styles.input} rows={2} value={actions} onChange={(e) => setActions(e.target.value)} /></div>
              <button className={styles.submit} type="button" disabled={busy || !rootCause.trim()} onClick={() => void run(() => platformApi.post(`/platform/incidents/${sel.id}/close`,
                { rootCause: rootCause.trim(), actions: actions.split("\n").map((a) => a.trim()).filter(Boolean) }), "Case closed.", () => { setRootCause(""); setActions(""); })}>Close case</button>
            </div>
          )}
        </section>
      )}
    </main>
  );
}
