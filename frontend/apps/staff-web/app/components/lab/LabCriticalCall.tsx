"use client";

// PHL-050: the "criticalcall" overlay on lab/validate: each open critical alert with its countdown, the escalation steps and the call-log form.
// The lab manager logs the phone call with read-back here; the server closes the alert only after the last step and a reached call with read-back.
import { useCallback, useEffect, useState } from "react";
import lab from "./lab.module.css";
import { api, errorText } from "../../lib/api";
import { callBody, callDue, callProblem, countdown, stepLabel, type CriticalAlert } from "../../lib/labCritical";

export default function LabCriticalCall() {
  const [alerts, setAlerts] = useState<CriticalAlert[]>([]);
  const [now, setNow] = useState(() => Date.now());
  const load = useCallback(async () => {
    try { setAlerts(await api.get<CriticalAlert[]>("/lab/critical-alerts?status=open")); } catch { /* the next poll retries */ }
  }, []);
  useEffect(() => {
    void Promise.resolve().then(load);
    const poll = setInterval(() => void load(), 10_000);
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [load]);
  if (alerts.length === 0) return null;
  return (
    <section aria-label="Critical values" data-testid="criticalcall">
      <h2>Critical values awaiting a doctor</h2>
      {alerts.map((a) => <Card key={a.id} a={a} now={now} onLogged={load} />)}
    </section>
  );
}

function Card({ a, now, onLogged }: { a: CriticalAlert; now: number; onLogged: () => Promise<void> }) {
  const [name, setName] = useState("");
  const [outcome, setOutcome] = useState("reached");
  const [readBack, setReadBack] = useState(false);
  const [note, setNote] = useState("");
  const [error, setError] = useState<string | null>(null);
  const submit = async () => {
    const p = callProblem(name);
    if (p) { setError(p); return; }
    try {
      await api.post(`/lab/critical-alerts/${a.id}/calls`, callBody(name, outcome, readBack, note));
      setError(null); setName(""); setNote(""); setReadBack(false);
      await onLogged();
    } catch (e) {
      setError(errorText(e, "Couldn't log the call. Try again."));
    }
  };
  return (
    <div className={`${lab.notice} ${lab.noticeError}`} style={{ display: "grid", gap: 8 }}>
      <strong>{a.testName ?? "Result"} {a.value ?? ""} {a.unit ?? ""} — {countdown(a.ackDeadline, now)}</strong>
      <ol aria-label="Escalation steps">
        {a.steps.map((s) => <li key={s.step}>{stepLabel(s)} — {s.outcome}</li>)}
      </ol>
      {callDue(a) && <span>Every step has run: phone the doctor and log the call with read-back.</span>}
      <form onSubmit={(e) => { e.preventDefault(); void submit(); }} style={{ display: "flex", flexWrap: "wrap", gap: 8, alignItems: "center" }}>
        <input aria-label="Person called" placeholder="Person called" value={name} onChange={(e) => setName(e.target.value)} />
        <select aria-label="Outcome" value={outcome} onChange={(e) => setOutcome(e.target.value)}>
          <option value="reached">Reached</option><option value="no_answer">No answer</option><option value="voicemail">Voicemail</option>
        </select>
        <label><input type="checkbox" checked={readBack} onChange={(e) => setReadBack(e.target.checked)} /> Read back confirmed</label>
        <input aria-label="Note" placeholder="Note" value={note} onChange={(e) => setNote(e.target.value)} />
        <button type="submit">Log call</button>
      </form>
      {a.calls.length > 0 && <ul aria-label="Calls logged">{a.calls.map((c) => <li key={c.id}>{c.calledName}: {c.outcome}{c.readBack ? ", read back" : ""}</li>)}</ul>}
      {error && <span role="status">{error}</span>}
    </div>
  );
}
