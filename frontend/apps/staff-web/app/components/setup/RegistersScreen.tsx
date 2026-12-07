"use client";

import { useCallback, useEffect, useState } from "react";
import ph from "./pharmacy.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import ApproverStep, { type Approval } from "./ApproverStep";
import { REGISTER_TYPES, correctableFor, defaultRange, draftProblem, isWitnessType, linkText, mismatches, rangeQuery, witnessProblem, type Draft, type RegisterBalance } from "../../lib/registers";
import type { PharmacyRegisterEntry, PharmacyRegisterPage } from "@nabd/api-client/generated";

type CounterRules = { pharmacistOnDuty: boolean }; // the one field read here; the checkout feature owns the full shape
const NO_WITNESS: Approval = { approverStaffId: "", approverPin: "" };
const EMPTY: Draft = { field: "patient_address", newValue: "", reason: "" };
const today = () => new Date().toLocaleDateString("en-CA"); // shortcut: browser date, not the clinic's; the server clamps by clinic date, fix with the clinic-date helper

/** PHL-022: the inspector's view of a controlled-drug register: tabs by type, a date range, PDF/CSV export, corrections inline under the row they fix. */
export default function RegistersScreen() {
  const [type, setType] = useState<string>(REGISTER_TYPES[0].type);
  const [range, setRange] = useState(() => defaultRange(today()));
  const [rows, setRows] = useState<PharmacyRegisterEntry[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [noPharmacist, setNoPharmacist] = useState(false);
  const [fixing, setFixing] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft>(EMPTY);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [witness, setWitness] = useState<Approval>(NO_WITNESS);
  const [balances, setBalances] = useState<RegisterBalance[] | null>(null);
  const [balanceError, setBalanceError] = useState<string | null>(null);
  const [resolving, setResolving] = useState<{ flagId: string; note: string; problem: string | null } | null>(null);

  const loadBalances = useCallback(async () => {
    if (!isWitnessType(type)) { setBalances(null); return; }
    setBalanceError(null);
    try { setBalances(await api.get<RegisterBalance[]>(`/pharmacy/registers/${type}/balances`)); }
    catch (e) { setBalanceError(errorText(e, "Couldn't load the register balances.")); }
  }, [type]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- reload the balances when the register tab changes
  useEffect(() => { setBalances(null); void Promise.resolve().then(() => loadBalances()); }, [loadBalances]);

  const resolve = async () => {
    if (!resolving) return;
    if (!resolving.note.trim()) { setResolving({ ...resolving, problem: "Say what was found and fixed." }); return; }
    try {
      await api.post(`/pharmacy/registers/${type}/flags/${resolving.flagId}/resolve`, { note: resolving.note.trim() });
      setResolving(null); await loadBalances();
    } catch (e) { setResolving({ ...resolving, problem: errorText(e, "Couldn't close the flag.") }); }
  };

  const load = useCallback(async (cursor?: string) => {
    setError(null);
    try {
      const p = await api.get<PharmacyRegisterPage>(`/pharmacy/registers/${type}?${rangeQuery(range.from, range.to, cursor ? { cursor } : {})}`);
      setRows((cur) => (cursor && cur ? [...cur, ...(p.entries ?? [])] : p.entries ?? []));
      setNext(p.nextCursor ?? null);
    } catch (e) { setError(errorText(e, "Couldn't load the register.")); }
  }, [type, range]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- clear the table before the next page of the new range loads
  useEffect(() => { setRows(null); void Promise.resolve().then(() => load()); }, [load]);
  // The warning only: the sale and its entry are never blocked (CEO-27).
  useEffect(() => { api.get<CounterRules>("/pharmacy/counter-rules").then((r) => setNoPharmacist(!r.pharmacistOnDuty)).catch(() => {}); }, []);

  const download = async (format: "pdf" | "csv") => {
    try {
      const blob = await api.get<Blob>(`/pharmacy/registers/${type}/export?${rangeQuery(range.from, range.to, { format })}`, { as: "blob" });
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `register-${type}-${range.from}-${range.to}.${format}`;
      a.click();
      URL.revokeObjectURL(a.href);
    } catch (e) { setError(errorText(e, "Couldn't export the register.")); }
  };

  const correct = async (e: React.FormEvent, id: string) => {
    e.preventDefault();
    const p = draftProblem(draft) ?? witnessProblem(type, witness);
    if (p) { setProblem(p); return; }
    setBusy(true); setProblem(null);
    try {
      await api.post(`/pharmacy/registers/${type}/corrections`, { correctsEntryId: id, ...draft, newValue: draft.newValue.trim(), reason: draft.reason.trim(), ...(isWitnessType(type) ? { witnessStaffId: witness.approverStaffId, witnessPin: witness.approverPin } : {}) }, { idempotencyKey: crypto.randomUUID() });
      setFixing(null); setDraft(EMPTY); setWitness(NO_WITNESS);
      await load();
    } catch (err) { setProblem(errorText(err, "Couldn't record the correction.")); setWitness({ ...witness, approverPin: "" }); }
    finally { setBusy(false); }
  };

  return (
    <>
      {noPharmacist && <p className={ph.warn} role="status">No registered pharmacist on duty. Sales still complete and are entered in the register.</p>}
      <div role="tablist" aria-label="Register type" className={ph.formRow}>
        {REGISTER_TYPES.map((t) => (
          <button key={t.type} role="tab" aria-selected={t.type === type} className={ph.stepBtn} style={{ width: "auto", padding: "0 12px" }} onClick={() => { setType(t.type); setFixing(null); setResolving(null); }}>{t.label}</button>
        ))}
      </div>
      {isWitnessType(type) && (balanceError ? <ErrorState message={balanceError} onRetry={() => void loadBalances()} /> : balances === null ? <Skeleton rows={2} label="Loading the balances" /> : (
        <div className={ph.rule}>
          {mismatches(balances).length > 0 && (
            <p className={`${ph.notice} ${ph.noticeError}`} role="alert">
              {mismatches(balances).length} {mismatches(balances).length === 1 ? "batch differs" : "batches differ"} from the register. Find the cause and record the missing movement with a witness; nothing is adjusted for you.
            </p>
          )}
          {balances.length === 0 ? <EmptyState icon="scroll" title="No batch is in this register yet" /> : (
            <table className={ph.ruleTable}>
              <thead><tr><th scope="col">Drug</th><th scope="col">Batch</th><th scope="col">Register balance</th><th scope="col">On hand</th><th scope="col" /></tr></thead>
              <tbody>
                {balances.map((b) => (
                  <tr key={b.batchId} style={!b.matches || b.flagId ? { background: "var(--nb-surface-2)" } : undefined}>
                    <td>{b.itemName}</td><td>{b.batchNo}</td><td>{b.registerBalance}</td><td>{b.onHand}</td>
                    <td>{b.flagId ? (resolving?.flagId === b.flagId ? (
                      <span className={ph.formRow}>
                        <input aria-label="What was found and fixed" placeholder="What was found and fixed" value={resolving.note} onChange={(e) => setResolving({ ...resolving, note: e.target.value })} />
                        <button type="button" onClick={() => void resolve()}>Close flag</button>
                        <button type="button" onClick={() => setResolving(null)}>Cancel</button>
                        {resolving.problem && <span role="alert" className={ph.dim}>{resolving.problem}</span>}
                      </span>
                    ) : <button type="button" onClick={() => setResolving({ flagId: b.flagId ?? "", note: "", problem: null })}>Resolve flag</button>) : b.matches ? "Matches" : "Differs"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      ))}
      <div className={ph.formRow} style={{ margin: "16px 0" }}>
        <label>From <input type="date" value={range.from} max={range.to} onChange={(e) => setRange({ ...range, from: e.target.value })} /></label>
        <label>To <input type="date" value={range.to} min={range.from} onChange={(e) => setRange({ ...range, to: e.target.value })} /></label>
        <button type="button" onClick={() => void download("pdf")}>Export PDF</button>
        <button type="button" onClick={() => void download("csv")}>Export CSV</button>
      </div>
      {error ? <ErrorState message={error} onRetry={() => void load()} /> : rows === null ? <Skeleton rows={4} label="Loading the register" /> : rows.length === 0 ? (
        <EmptyState icon="scroll" title="No entries in this range" />
      ) : (
        <div className={ph.rule}>
          <table className={ph.ruleTable}>
            <thead><tr><th scope="col">#</th><th scope="col">Date</th><th scope="col">Patient</th><th scope="col">Prescriber</th><th scope="col">Drug</th><th scope="col">Batch</th><th scope="col">Qty</th>{isWitnessType(type) && <th scope="col">Balance</th>}<th scope="col" /></tr></thead>
            <tbody>
              {rows.map((r) => (
                <FragmentRow key={r.id} r={r} type={type} witness={witness} onWitness={setWitness} open={fixing === r.id} draft={draft} problem={problem} busy={busy}
                  onOpen={() => { setFixing(fixing === r.id ? null : r.id ?? null); setDraft(EMPTY); setProblem(null); }}
                  onDraft={setDraft} onSubmit={(e) => void correct(e, r.id ?? "")} />
              ))}
            </tbody>
          </table>
          {next && <button type="button" onClick={() => void load(next)}>Load more</button>}
        </div>
      )}
    </>
  );
}

function FragmentRow({ r, type, witness, onWitness, open, draft, problem, busy, onOpen, onDraft, onSubmit }: {
  r: PharmacyRegisterEntry; type: string; witness: Approval; onWitness: (a: Approval) => void; open: boolean; draft: Draft; problem: string | null; busy: boolean;
  onOpen: () => void; onDraft: (d: Draft) => void; onSubmit: (e: React.FormEvent) => void;
}) {
  const link = linkText(r);
  return (
    <>
      <tr style={link ? { background: "var(--nb-surface-2)" } : undefined}>
        <td>{r.seq}</td><td>{r.entryDate}</td>
        <td>{r.patientName}<div className={ph.sub}>{r.patientAddress}</div></td>
        <td>{r.prescriberName}<div className={ph.sub}>{r.prescriberRegNo}</div></td>
        <td>{r.itemName}{link && <div className={ph.sub}>{link}: {r.correctionReason}</div>}</td>
        <td>{r.batchNo}</td><td>{r.qty}</td>{isWitnessType(type) && <td>{r.runningBalance}</td>}
        <td>{!link && <button type="button" onClick={onOpen}>{open ? "Cancel" : "Correct"}</button>}</td>
      </tr>
      {open && (
        <tr><td colSpan={9}>
          <form className={ph.formRow} onSubmit={onSubmit}>
            <select aria-label="Field" value={draft.field} onChange={(e) => onDraft({ ...draft, field: e.target.value })}>
              {correctableFor(type).map((c) => <option key={c.field} value={c.field}>{c.label}</option>)}
            </select>
            <input aria-label="Corrected value" placeholder="Corrected value" value={draft.newValue} onChange={(e) => onDraft({ ...draft, newValue: e.target.value })} />
            <input aria-label="Reason" placeholder="Reason" value={draft.reason} onChange={(e) => onDraft({ ...draft, reason: e.target.value })} />
            {isWitnessType(type) && <ApproverStep idPrefix="rg" value={witness} onChange={onWitness} />}
            <button type="submit" disabled={busy}>Record correction</button>
            {problem && <span role="alert" className={ph.dim}>{problem}</span>}
          </form>
        </td></tr>
      )}
    </>
  );
}
