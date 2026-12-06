"use client";

import { useCallback, useEffect, useState } from "react";
import styles from "./account.module.css";
import { storeTokens } from "../../lib/apiClient";
import { api, reasonText } from "../../lib/api";
import ThemeSwitch from "../../shell/ThemeSwitch";
import PushToggle from "../../components/pwa/PushToggle";
import DeviceNameCard from "./DeviceNameCard";
import SupportTicketCard from "./SupportTicketCard";
import { can } from "../../lib/permissions";
import { requestStepUpToken } from "../../lib/stepUp";
import { usePatientSearch, type PatientHit } from "../../lib/usePatientSearch";

// E05: self-service security — MFA enrollment (NB-042), session list/revoke (NB-043), and
// self-activated emergency access (NB-048). All work against a normal logged-in access token.
type Session = { id: string; device: string | null; ip: string | null; lastSeenAt: string; current: boolean };

export default function AccountPage() {
  const [sessions, setSessions] = useState<Session[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [enrolling, setEnrolling] = useState(false);
  const [secretBase32, setSecretBase32] = useState("");
  const [code, setCode] = useState("");
  const [recoveryCodes, setRecoveryCodes] = useState<string[] | null>(null);
  const [mfaError, setMfaError] = useState<string | null>(null);
  const [mfaBusy, setMfaBusy] = useState(false);

  const [bgReason, setBgReason] = useState("");
  const [bgReasonCode, setBgReasonCode] = useState("unconscious_patient"); // the server's four reason codes (PLT-012)
  const [bgCode, setBgCode] = useState(""); // authenticator code: the emergency confirmation is a fresh MFA step-up
  const [bgBusy, setBgBusy] = useState(false);
  const [bgError, setBgError] = useState<string | null>(null);
  const [bgActive, setBgActive] = useState(false);
  // IDC-030: the grant is for ONE patient, chosen from a search (never a typed id)
  const [bgQuery, setBgQuery] = useState("");
  const [bgPatient, setBgPatient] = useState<PatientHit | null>(null);
  const bgSearch = usePatientSearch(bgQuery, 6);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setSessions(await api.get<Session[]>("/auth/sessions"));
    } catch (e) {
      setError(reasonText(e, "Couldn't load your sessions."));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void Promise.resolve().then(load);
  }, [load]);

  async function revoke(id: string) {
    setError(null);
    try {
      await api.delete(`/auth/sessions/${id}`);
    } catch (e) {
      setError(reasonText(e, "Couldn't revoke that session."));
      return;
    }
    setSessions((prev) => prev.filter((s) => s.id !== id));
  }

  async function startEnroll() {
    setMfaError(null);
    setRecoveryCodes(null);
    let body: { secretBase32: string };
    try {
      body = await api.post<{ secretBase32: string }>("/auth/mfa/enroll");
    } catch (e) {
      setMfaError(reasonText(e, "Couldn't start setup."));
      return;
    }
    setSecretBase32(body.secretBase32);
    setEnrolling(true);
    setCode("");
  }

  async function confirmEnroll(e: React.FormEvent) {
    e.preventDefault();
    setMfaError(null);
    setMfaBusy(true);
    try {
      const body = await api.post<{ recoveryCodes: string[] }>("/auth/mfa/confirm", { code });
      setRecoveryCodes(body.recoveryCodes);
      setEnrolling(false);
    } catch (e) {
      setMfaError(reasonText(e, "That code didn't match."));
    } finally {
      setMfaBusy(false);
    }
  }

  async function activateBreakGlass(e: React.FormEvent) {
    e.preventDefault();
    setBgError(null);
    if (!bgPatient) {
      setBgError("Choose the patient this emergency access is for.");
      return;
    }
    if (bgReason.trim().length < 10) {
      setBgError("Please describe the emergency (at least 10 characters).");
      return;
    }
    setBgBusy(true);
    try {
      const su = await requestStepUpToken(bgCode, "break_glass");
      if ("error" in su) { setBgError(su.error); return; }
      storeTokens(await api.post<Parameters<typeof storeTokens>[0]>("/auth/break-glass/activate", { reasonCode: bgReasonCode, reasonText: bgReason.trim(), patientId: bgPatient.id },
        { headers: { "X-Step-Up-Token": su.token } }));
      setBgActive(true);
      setBgReason("");
      setBgCode("");
      setBgQuery("");
    } catch (e) {
      setBgError(reasonText(e, "Couldn't activate emergency access."));
    } finally {
      setBgBusy(false);
    }
  }

  return (
    <main className={styles.page}>
      <h1 className={styles.title}>Account & Security</h1>
      <p className={styles.subtitle}>Manage two-factor authentication, active sessions, and emergency access.</p>

      {/* FEF-025: same choice as the user menu */}
      <div className={styles.card}><ThemeSwitch variant="page" /></div>

      {/* FEF-048: "patient ready" push on this device (doctors only) */}
      <PushToggle />

      <h2 className={styles.sectionTitle}>Two-factor authentication</h2>
      <div className={styles.card}>
        {mfaError && <div className={styles.formError} role="alert">{mfaError}</div>}
        {recoveryCodes ? (
          <>
            <p className={styles.muted} style={{ marginBottom: "8px" }}>
              Two-factor authentication is enabled. Save these one-time recovery codes — each works once.
            </p>
            <div className={styles.recoveryCodes}>{recoveryCodes.map((c) => <span key={c}>{c}</span>)}</div>
          </>
        ) : enrolling ? (
          <form onSubmit={confirmEnroll}>
            <p className={styles.muted} style={{ marginBottom: "8px" }}>Add this secret to your authenticator app, then enter the code it shows.</p>
            <div className={styles.secretBox}>{secretBase32}</div>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="mfaCode">Authentication code</label>
              <input id="mfaCode" className={styles.input} inputMode="numeric" pattern="[0-9]{6}" maxLength={6}
                value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} required />
            </div>
            <button className={styles.btnPrimary} type="submit" disabled={mfaBusy || code.length !== 6}>
              {mfaBusy ? "Confirming…" : "Confirm & enable"}
            </button>
          </form>
        ) : (
          <button className={styles.btnPrimary} onClick={startEnroll}>Set up two-factor authentication</button>
        )}
      </div>

      <DeviceNameCard />
      <SupportTicketCard />

      <h2 className={styles.sectionTitle}>Active sessions</h2>
      <div className={styles.card}>
        {loading ? (
          <div className={styles.state}>Loading…</div>
        ) : error ? (
          <div className={styles.state}>{error}</div>
        ) : sessions.length === 0 ? (
          <div className={styles.state}>No active sessions.</div>
        ) : (
          sessions.map((s) => (
            <div className={styles.row} key={s.id}>
              <div>
                <div>{s.device || "Unknown device"} {s.current && <span className={styles.pill}>This device</span>}</div>
                <div className={styles.muted}>{s.ip} · last seen {new Date(s.lastSeenAt).toLocaleString()}</div>
              </div>
              {!s.current && <button className={styles.btnDanger} onClick={() => revoke(s.id)}>Revoke</button>}
            </div>
          ))
        )}
      </div>

      {can("clinical:breakGlass") && <>
      <h2 className={styles.sectionTitle}>Emergency access</h2>
      <div className={styles.card}>
        {bgActive ? (
          <p className={styles.muted} role="status">Emergency access activated for {bgPatient?.name ?? "the chosen patient"} only. It expires automatically in 30 minutes, every read is logged and the owner has been notified.</p>
        ) : (
          <form onSubmit={activateBreakGlass}>
            <p className={styles.muted} style={{ marginBottom: "8px" }}>
              Opens one patient&apos;s restricted records for 30 minutes. Requires a reason and is always audited and reviewed afterwards.
            </p>
            {bgError && <div className={styles.formError} role="alert">{bgError}</div>}
            <div className={styles.field}>
              <label className={styles.label} htmlFor="bgPatient">Patient</label>
              {bgPatient ? (
                <div>{bgPatient.name} · {bgPatient.mrn} <button type="button" className={styles.btnDanger} onClick={() => setBgPatient(null)}>Change</button></div>
              ) : (
                <>
                  <input id="bgPatient" className={styles.input} value={bgQuery} onChange={(e) => setBgQuery(e.target.value)} placeholder="Name, MRN or phone" autoComplete="off" />
                  {bgSearch.failed && <div className={styles.formError} role="alert">Couldn&apos;t search patients. Try again.</div>}
                  {bgSearch.empty && <div className={styles.muted}>No patient found.</div>}
                  {bgSearch.results.map((p) => (
                    <button key={p.id} type="button" className={styles.btnDanger} onClick={() => setBgPatient(p)}>{p.name} · {p.mrn}</button>
                  ))}
                </>
              )}
            </div>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="bgReasonCode">Reason type</label>
              <select id="bgReasonCode" className={styles.input} value={bgReasonCode} onChange={(e) => setBgReasonCode(e.target.value)}>
                <option value="unconscious_patient">Unconscious patient</option>
                <option value="life_threatening">Life-threatening condition</option>
                <option value="no_treating_clinician_available">No treating clinician available</option>
                <option value="other">Other</option>
              </select>
            </div>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="bgReason">Reason</label>
              <textarea id="bgReason" className={styles.textarea} value={bgReason} onChange={(e) => setBgReason(e.target.value)} required />
            </div>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="bgCode">Authenticator code</label>
              <input id="bgCode" className={styles.input} inputMode="numeric" pattern="[0-9]{6}" maxLength={6} autoComplete="one-time-code"
                value={bgCode} onChange={(e) => setBgCode(e.target.value.replace(/\D/g, ""))} required />
            </div>
            <button className={styles.btnDanger} type="submit" disabled={bgBusy || bgCode.length !== 6}>{bgBusy ? "Activating…" : "Activate emergency access"}</button>
          </form>
        )}
      </div>
      </>}
    </main>
  );
}
