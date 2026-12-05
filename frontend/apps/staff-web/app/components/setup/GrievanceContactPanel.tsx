"use client";

// IDC-025: the facility's named grievance / privacy officer, printed on the public notice page. Required before go-live in India and KSA
// (the server reports grievanceContactMissing). Saving needs setup:edit and a fresh authenticator code; without setup:edit the form is absent.
import { useCallback, useEffect, useState } from "react";
import styles from "../../(clinic)/setup/setup.module.css";
import { ErrorState, Skeleton } from "../ui/StateViews";
import { can } from "../../lib/permissions";
import { ApiError, api } from "../../lib/api";
import { requestStepUpToken } from "../../lib/stepUp";
import { grievanceError, isStepUpCode, type GrievanceContact } from "../../lib/privacyNotice";

export default function GrievanceContactPanel() {
  const [form, setForm] = useState<GrievanceContact | null>(null);
  const [missing, setMissing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [fail, setFail] = useState<string | null>(null);
  const [ok, setOk] = useState(false);
  const mayEdit = can("setup:edit");

  const load = useCallback(async () => {
    try {
      const [c, m] = await Promise.all([api.get<GrievanceContact>("/setup/consent-contact"), api.get<{ grievanceContactMissing: boolean }>("/settings/privacy/metrics")]);
      setForm({ name: c.name ?? "", email: c.email ?? "", phone: c.phone ?? "" }); setMissing(m.grievanceContactMissing); setError(null);
    } catch (e) { setError(e instanceof ApiError && e.status < 500 ? e.detail || "Could not load the grievance contact." : "Could not reach the server. Check your connection."); }
  }, []);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  if (error && !form) return <ErrorState message={error} onRetry={() => void load()} />;
  if (!form) return <Skeleton rows={3} label="Loading grievance contact" />;
  const invalid = grievanceError(form);

  async function save() {
    if (!form) return;
    setBusy(true); setFail(null); setOk(false);
    const su = await requestStepUpToken(code);
    if ("error" in su) { setFail(su.error); setBusy(false); return; }
    try {
      await api.put("/settings/privacy/grievance-contact", { name: form.name.trim(), email: form.email.trim(), phone: form.phone.trim() || undefined }, { headers: { "X-Step-Up-Token": su.token } });
      setOk(true); setCode(""); await load();
    } catch (e) {
      setFail(!(e instanceof ApiError) ? "Could not reach the server. Check your connection." : e.status >= 500 ? "The server had a problem. Try again in a moment." : e.detail || "Could not save.");
    }
    setBusy(false);
  }

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>Grievance officer</h2>
      {missing && <div className={styles.errorState} role="alert">Name a grievance officer. Your clinic cannot go live without one.</div>}
      <label className={styles.label} htmlFor="gr-name">Name</label>
      <input id="gr-name" className={styles.input} style={{ minBlockSize: 44 }} value={form.name} readOnly={!mayEdit} maxLength={200} onChange={(e) => { setForm({ ...form, name: e.target.value }); setOk(false); }} />
      <label className={styles.label} htmlFor="gr-email">Email</label>
      <input id="gr-email" type="email" className={styles.input} style={{ minBlockSize: 44 }} value={form.email} readOnly={!mayEdit} maxLength={200} onChange={(e) => { setForm({ ...form, email: e.target.value }); setOk(false); }} />
      <label className={styles.label} htmlFor="gr-phone">Phone (optional)</label>
      <input id="gr-phone" type="tel" className={styles.input} style={{ minBlockSize: 44 }} value={form.phone} readOnly={!mayEdit} maxLength={40} onChange={(e) => { setForm({ ...form, phone: e.target.value }); setOk(false); }} />
      {mayEdit && (
        <div className={styles.row}>
          <input className={styles.input} inputMode="numeric" autoComplete="one-time-code" maxLength={6} aria-label="Authenticator code" placeholder="6-digit code"
            value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} style={{ minBlockSize: 44 }} />
          <button type="button" className={styles.btnPrimary} style={{ minBlockSize: 44 }} onClick={() => void save()} disabled={busy || invalid !== null || !isStepUpCode(code)}>Save officer</button>
        </div>
      )}
      {mayEdit && invalid && <div className={styles.label} role="status">{invalid}</div>}
      {fail && <div className={styles.errorState} role="alert">{fail}</div>}
      {ok && <div className={styles.notice} role="status">Grievance officer saved. It now shows on your public privacy notice.</div>}
    </div>
  );
}
