"use client";

// PHL-054: the QC tab of the lab catalogue: enter a QC run, the Levey-Jennings chart (SVG) with the +-1/2/3 SD lines and rule marks, the open
// rejections with a corrective-action form, and the monthly summary PDF. The whole section is absent without lab:qc.
import { useCallback, useEffect, useState } from "react";
import lab from "./lab.module.css";
import { api, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import {
  SD_LINES, chartModel, correctiveProblem, entryProblem, ruleText, runBody, runSummary, yOf,
  type QcChart, type QcEvaluation, type QcLot, type QcViolation,
} from "../../lib/labQc";

const W = 640, H = 240;

export default function LabQc() {
  const allowed = can("lab:qc");
  const [lots, setLots] = useState<QcLot[] | null>(null);
  const [violations, setViolations] = useState<QcViolation[]>([]);
  const [lotId, setLotId] = useState("");
  const [pick, setTestId] = useState("");
  const [chart, setChart] = useState<QcChart | null>(null);
  const [values, setValues] = useState<Record<string, string>>({});
  const [msg, setMsg] = useState<{ tone: "ok" | "warn" | "error"; text: string } | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [tick, setTick] = useState(0);
  const [busy, setBusy] = useState(false);
  const [action, setAction] = useState<Record<string, string>>({});

  const load = useCallback(async () => {
    try {
      const [l, v] = await Promise.all([api.get<QcLot[]>("/lab/qc/lots"), api.get<QcViolation[]>("/lab/qc/violations?open=true")]);
      setLots(l); setViolations(v); setLoadError(null);
      setLotId((cur) => cur || l[0]?.id || "");
    } catch (e) { setLoadError(errorText(e, "Couldn't load QC. Try again.")); }
  }, []);
  useEffect(() => { if (allowed) void Promise.resolve().then(load); }, [allowed, load]);

  const lot = lots?.find((l) => l.id === lotId);
  const analytes = Array.from(new Set(lot?.targets.map((t) => t.testId) ?? []));
  const testId = analytes.includes(pick) ? pick : analytes[0] ?? "";
  useEffect(() => {
    if (!lotId || !testId) return;
    let live = true;
    api.get<QcChart>(`/lab/qc/charts?testId=${testId}&lotId=${lotId}`)
      .then((c) => { if (live) setChart(c); })
      .catch((e) => { if (live) setLoadError(errorText(e, "Couldn't load the chart.")); });
    return () => { live = false; };
  }, [lotId, testId, tick]);

  if (!allowed) return null;
  const rows = (lot?.targets ?? []).map((t) => ({ testId: t.testId, level: t.level, value: values[`${t.testId}:${t.level}`] ?? "" }));
  const name = (id: string) => lot?.targets.find((t) => t.testId === id)?.testName ?? violations.find((v) => v.testId === id)?.testName ?? id.slice(0, 8);

  const submit = async () => {
    const p = entryProblem(lotId, rows);
    if (p) { setMsg({ tone: "error", text: p }); return; }
    setBusy(true);
    try {
      const r = await api.post<{ evaluations: QcEvaluation[] }>("/lab/qc/runs", runBody(lotId, rows));
      setMsg(runSummary(r.evaluations)); setValues({});
      await load(); setTick((n) => n + 1);
    } catch (e) { setMsg({ tone: "error", text: errorText(e, "Couldn't record the run. Nothing was saved.") }); } finally { setBusy(false); }
  };
  const correct = async (v: QcViolation) => {
    const text = action[v.runId] ?? "";
    const p = correctiveProblem(text);
    if (p) { setMsg({ tone: "error", text: p }); return; }
    try {
      await api.post(`/lab/qc/runs/${v.runId}/corrective-actions`, { action: text.trim() });
      setMsg({ tone: "ok", text: "Corrective action recorded. Run QC again: a passing run lifts the block." });
      await load();
    } catch (e) { setMsg({ tone: "error", text: errorText(e, "Couldn't record the corrective action.") }); }
  };
  const summaryPdf = async () => {
    try {
      const month = new Date().toISOString().slice(0, 7);
      const pdf = await api.get<Blob>(`/lab/qc/summary/pdf?month=${month}`, { as: "blob" });
      const a = document.createElement("a");
      a.href = URL.createObjectURL(pdf); a.download = `qc-summary-${month}.pdf`; a.click(); URL.revokeObjectURL(a.href);
    } catch (e) { setMsg({ tone: "error", text: errorText(e, "Couldn't export the summary.") }); }
  };

  return (
    <section aria-label="Quality control" data-testid="lab-qc" style={{ display: "grid", gap: 12 }}>
      <h2>Quality control</h2>
      {loadError && <div className={`${lab.notice} ${lab.noticeError}`} role="alert">{loadError} <button type="button" onClick={() => void load()}>Retry</button></div>}
      {lots === null && !loadError && <p>Loading QC...</p>}
      {lots !== null && lots.length === 0 && <p>No QC lot yet. Register a lot with its target mean and SD to start daily QC.</p>}
      {violations.filter((v) => v.status === "reject").map((v) => (
        <div key={v.id} className={`${lab.notice} ${lab.noticeError}`} style={{ display: "grid", gap: 6 }} data-testid="qc-violation">
          <strong>{v.testName}: {ruleText(v.rule)}. Validation is blocked.</strong>
          {v.correctiveAction ? <span>Corrective action: {v.correctiveAction}. Waiting for a passing run.</span> : (
            <form onSubmit={(e) => { e.preventDefault(); void correct(v); }} style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
              <input aria-label="Corrective action" placeholder="Corrective action taken" value={action[v.runId] ?? ""} onChange={(e) => setAction({ ...action, [v.runId]: e.target.value })} />
              <button type="submit">Record corrective action</button>
            </form>
          )}
        </div>
      ))}
      {lot && (
        <form onSubmit={(e) => { e.preventDefault(); void submit(); }} style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "end" }}>
          <label>Lot <select value={lotId} onChange={(e) => setLotId(e.target.value)}>{lots?.map((l) => <option key={l.id} value={l.id}>{l.material} {l.lotNo}</option>)}</select></label>
          {lot.targets.map((t) => (
            <label key={`${t.testId}:${t.level}`}>{name(t.testId)} L{t.level} (target {t.mean} SD {t.sd})
              <input inputMode="decimal" value={values[`${t.testId}:${t.level}`] ?? ""} onChange={(e) => setValues({ ...values, [`${t.testId}:${t.level}`]: e.target.value })} />
            </label>
          ))}
          <button type="submit" disabled={busy}>Record QC run</button>
          <button type="button" onClick={() => void summaryPdf()}>Monthly summary PDF</button>
        </form>
      )}
      {msg && <div role="status" className={`${lab.notice} ${msg.tone === "error" ? lab.noticeError : ""}`}>{msg.text}</div>}
      {chart && testId && chart.testId === testId && (
        <div>
          <label>Analyte <select value={testId} onChange={(e) => setTestId(e.target.value)}>{analytes.map((a) => <option key={a} value={a}>{name(a)}</option>)}</select></label>
          {chart.points.length === 0 ? <p>No QC values in the last 30 days.</p> : chart.targets.map((t) => (
            <svg key={t.level} viewBox={`-40 -10 ${W + 60} ${H + 20}`} role="img" aria-label={`Levey-Jennings chart, level ${t.level}`} style={{ width: "100%", maxWidth: 720 }}>
              {SD_LINES.map((s) => (
                <g key={s}><line x1={0} x2={W} y1={yOf(s, H)} y2={yOf(s, H)} stroke="var(--nb-border, #888)" strokeDasharray={s === 0 ? undefined : "4 4"} />
                  <text x={-6} y={yOf(s, H) + 4} textAnchor="end" fontSize={11} fill="currentColor">{s === 0 ? "mean" : `${s > 0 ? "+" : ""}${s}SD`}</text></g>
              ))}
              <polyline fill="none" stroke="currentColor" strokeWidth={1.5} points={chartModel(chart.points, t.level, W, H).map((p) => `${p.x},${p.y}`).join(" ")} />
              {chartModel(chart.points, t.level, W, H).map((p) => (
                <circle key={p.runId} cx={p.x} cy={p.y} r={p.status === "accept" ? 4 : 6} fill={p.status === "reject" ? "var(--nb-danger, #d33)" : p.status === "warn" ? "var(--nb-warning, #e90)" : "currentColor"}>
                  <title>{p.value}{p.rules.length ? ` (${p.rules.join(", ")})` : ""}</title></circle>
              ))}
            </svg>
          ))}
        </div>
      )}
    </section>
  );
}
