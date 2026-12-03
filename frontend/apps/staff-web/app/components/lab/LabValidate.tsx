"use client";

// PHL-048: the pathologist's validation queue (per result or per sample, PIN step-up) and the amend dialog for released results.
// Rules live in lib/labValidate.ts; the server enforces them (403 same-user-validation, 409 qc-failed / not-released, 422 pin-invalid).
// shortcut: plain English strings like PHL-022, move to shell.json messages with the rest of the lab screens' i18n pass
import { useCallback, useEffect, useState } from "react";
import styles from "../../(clinic)/setup/setup.module.css";
import lab from "./lab.module.css";
import Dialog from "../ui/Dialog";
import LabCriticalCall from "./LabCriticalCall";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText } from "../../lib/api";
import { getPermissions } from "../../lib/session";
import { formatClinicDate } from "../../lib/clinicTime";
import { amendBody, blockReason, isCritical, pinProblem, refusal, selectable, valueText, type Amended, type Queue, type QueueResult, type QueueSample, type Validated } from "../../lib/labValidate";

type View = "pending" | "released";
type Pending = { sample: QueueSample; ids: string[] };

const failure = (e: unknown, fallback: string) =>
  (e instanceof ApiError ? refusal(e.status, typeof e.problem.type === "string" ? e.problem.type : e.code) : null) ?? errorText(e, fallback);

export default function LabValidate() {
  const canValidate = getPermissions().includes("lab:validate");
  const [view, setView] = useState<View>("pending");
  const [queue, setQueue] = useState<Queue | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [picked, setPicked] = useState<Record<string, boolean>>({});
  const [confirm, setConfirm] = useState<Pending | null>(null);
  const [amending, setAmending] = useState<QueueResult | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const load = useCallback(async (v: View) => {
    setLoading(true);
    setLoadError(null);
    try {
      setQueue(await api.get<Queue>(`/lab/validation?view=${v}`));
    } catch (e) {
      setQueue(null);
      setLoadError(errorText(e, "Couldn't load the validation queue."));
    } finally { setLoading(false); }
  }, []);
  useEffect(() => { if (canValidate) void Promise.resolve().then(() => load(view)); }, [canValidate, view, load]);

  if (!canValidate) return <main><EmptyState icon="shield" title="You don't have access to lab validation." /></main>;

  const single = queue?.singlePersonValidation ?? false;
  const flagPill = (f?: string | null) => f
    ? <span className={`${lab.flag} ${lab[`flag${isCritical(f) ? "C" : f}`] ?? ""}`}>{isCritical(f) ? `${f === "C" ? "Critical" : f} (critical)` : f}</span>
    : null;

  return (
    <main>
      <h1>Validation</h1>
      <LabCriticalCall />
      <div className={lab.tabs} role="tablist" aria-label="Results">
        {(["pending", "released"] as const).map((v) => (
          <button key={v} type="button" role="tab" aria-selected={view === v} className={view === v ? lab.tabOn : lab.tab} onClick={() => { setView(v); setPicked({}); setNotice(null); }}>
            {v === "pending" ? "Awaiting validation" : "Released (last 7 days)"}
          </button>
        ))}
      </div>
      {single && view === "pending" && <p className={lab.notice}>Single-person mode: you may validate results you entered; each is flagged in the audit log.</p>}
      {notice && <p className={lab.notice} role="status">{notice}</p>}

      {loading ? <Skeleton rows={6} label="Loading" />
        : loadError ? <ErrorState message={loadError} onRetry={() => void load(view)} retryLabel="Retry" />
        : !queue?.samples.length ? <EmptyState icon="info" title={view === "pending" ? "Nothing awaits validation." : "No results released in the last 7 days."} />
        : queue.samples.map((s) => {
          const ok = selectable(s, single);
          const chosen = s.results.filter((r) => picked[r.id]).map((r) => r.id);
          return (
            <section key={s.sampleId} aria-labelledby={`lv-${s.sampleId}`}>
              <div className={lab.bar}>
                <h2 id={`lv-${s.sampleId}`} dir="ltr">{s.accession}</h2>
                <span className={lab.sub}>{s.priority}{s.collectedAt ? ` · collected ${formatClinicDate(s.collectedAt)}` : ""}</span>
                {view === "pending" && (
                  <>
                    <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={!ok.length} onClick={() => setConfirm({ sample: s, ids: ok })}>
                      Validate sample ({ok.length})
                    </button>
                    {chosen.length > 0 && (
                      <button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => setConfirm({ sample: s, ids: chosen })}>Validate selected ({chosen.length})</button>
                    )}
                  </>
                )}
              </div>
              <div className={styles.tableWrap}>
                <table className={styles.table}>
                  <thead><tr>
                    {view === "pending" && <th scope="col"><span className="sr-only">Select</span></th>}
                    <th scope="col">Test</th><th scope="col">Result</th><th scope="col">Flag</th><th scope="col">{view === "pending" ? "QC" : "Status"}</th>
                    {view === "released" && <th scope="col"><span className="sr-only">Actions</span></th>}
                  </tr></thead>
                  <tbody>
                    {s.results.map((r) => {
                      const why = blockReason(r, single);
                      return (
                        <tr key={r.id}>
                          {view === "pending" && (
                            <td>
                              <input type="checkbox" className={lab.target} aria-label={`Select ${r.testName}`} disabled={!!why} checked={!!picked[r.id]}
                                onChange={(e) => setPicked((p) => ({ ...p, [r.id]: e.target.checked }))} />
                            </td>
                          )}
                          <td>{r.testName}<div className={lab.sub}>{r.testCode}{r.calculated ? " · calculated" : ""}</div></td>
                          <td dir="ltr" className={lab.num}>{valueText(r)}{r.comment && <div className={lab.sub}>{r.comment}</div>}</td>
                          <td>{flagPill(r.flag)}{r.deltaFlag && <div className={lab.delta}>Delta check</div>}</td>
                          <td>
                            {view === "pending"
                              ? <>{r.qcStatus === "none" ? <span className={lab.sub}>No QC run</span> : r.qcStatus}{why && <div className={lab.rowError}>{why}</div>}</>
                              : r.status === "amended" ? "Amended" : "Released"}
                          </td>
                          {view === "released" && (
                            <td><button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => setAmending(r)}>Amend</button></td>
                          )}
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            </section>
          );
        })}

      {confirm && (
        <ValidateDialog pending={confirm} onClose={() => setConfirm(null)} onDone={(v) => {
          setConfirm(null);
          setPicked({});
          setNotice(`Validated and released ${v.resultIds.length} result${v.resultIds.length === 1 ? "" : "s"}${v.selfValidated ? " (self-validation flagged in the audit log)" : ""}.`);
          void load(view);
        }} />
      )}
      {amending && (
        <AmendDialog result={amending} onClose={() => setAmending(null)} onDone={(a) => {
          setAmending(null);
          setNotice(`${amending.testName} amended: version ${a.version} is now current; earlier versions are kept. Tell the ordering doctor: automatic notice is not built yet.`);
          void load(view);
        }} />
      )}
    </main>
  );
}

function ValidateDialog({ pending, onClose, onDone }: { pending: Pending; onClose: () => void; onDone: (v: Validated) => void }) {
  const [pin, setPin] = useState("");
  const [comment, setComment] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const names = pending.sample.results.filter((r) => pending.ids.includes(r.id)).map((r) => r.testName).join(", ");

  async function submit() {
    const p = pinProblem(pin);
    if (p) { setError(p); return; }
    setBusy(true);
    setError(null);
    try {
      onDone(await api.post<Validated>(`/lab/samples/${pending.sample.sampleId}/validation`,
        { resultIds: pending.ids, pin, ...(comment.trim() ? { comment: comment.trim() } : {}) }));
    } catch (e) {
      setPin("");
      setError(failure(e, "Couldn't validate these results."));
    } finally { setBusy(false); }
  }

  return (
    <Dialog title={`Validate ${pending.sample.accession}`} onClose={onClose}>
      <form onSubmit={(e) => { e.preventDefault(); void submit(); }}>
        <p>{names}</p>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="lv-comment">Comment (optional)</label>
          <input id="lv-comment" className={styles.input} maxLength={500} value={comment} onChange={(e) => setComment(e.target.value)} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="lv-pin">Your PIN</label>
          <input id="lv-pin" className={`${styles.input} ${lab.target}`} type="password" inputMode="numeric" autoComplete="off" dir="ltr" maxLength={8} autoFocus
            value={pin} onChange={(e) => setPin(e.target.value.replace(/\D/g, ""))} aria-invalid={!!error} aria-describedby={error ? "lv-err" : undefined} />
        </div>
        {error && <p id="lv-err" className={lab.noticeError} role="alert">{error}</p>}
        <button type="submit" className={`${styles.btnPrimary} ${lab.target}`} disabled={busy}>{busy ? "Validating" : "Validate and release"}</button>
      </form>
    </Dialog>
  );
}

function AmendDialog({ result, onClose, onDone }: { result: QueueResult; onClose: () => void; onDone: (a: Amended) => void }) {
  const numeric = result.valueText == null;
  const [value, setValue] = useState("");
  const [reason, setReason] = useState("");
  const [pin, setPin] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit() {
    const b = amendBody({ value, reason, pin }, numeric);
    if ("problem" in b) { setError(b.problem); return; }
    setBusy(true);
    setError(null);
    try {
      onDone(await api.post<Amended>(`/lab/results/${result.id}/amendments`, b.body));
    } catch (e) {
      setPin("");
      setError(failure(e, "Couldn't amend this result."));
    } finally { setBusy(false); }
  }

  return (
    <Dialog title={`Amend ${result.testName}`} onClose={onClose}>
      <form onSubmit={(e) => { e.preventDefault(); void submit(); }}>
        <p>Current value <span dir="ltr">{valueText(result)}</span>. The amendment becomes a new version; the current one is kept.</p>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="la-value">Corrected value</label>
          <input id="la-value" className={`${styles.input} ${lab.target}`} dir="ltr" inputMode={numeric ? "decimal" : "text"} maxLength={200} autoFocus value={value} onChange={(e) => setValue(e.target.value)} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="la-reason">Reason</label>
          <input id="la-reason" className={styles.input} maxLength={500} placeholder="For example: haemolysed sample" value={reason} onChange={(e) => setReason(e.target.value)} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="la-pin">Your PIN</label>
          <input id="la-pin" className={`${styles.input} ${lab.target}`} type="password" inputMode="numeric" autoComplete="off" dir="ltr" maxLength={8}
            value={pin} onChange={(e) => setPin(e.target.value.replace(/\D/g, ""))} />
        </div>
        {error && <p className={lab.noticeError} role="alert">{error}</p>}
        <button type="submit" className={`${styles.btnPrimary} ${lab.target}`} disabled={busy}>{busy ? "Saving" : "Save amendment"}</button>
      </form>
    </Dialog>
  );
}
