"use client";
// IDC-029 owner.privacy: Settings > Privacy & access (visibility mode, department matrix, sensitive categories) and the "who can see this"
// simulator. The page is mounted only for setup:edit (AccessGate): no control exists for anyone else. Every save asks for a fresh
// authenticator code (single-use step-up bound to "access-policy"); the server re-checks floor rules (422) and the version (If-Match 412).
import { useState } from "react";
import { useTranslations } from "next-intl";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import AccessGate from "../../../components/ui/AccessGate";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import { api, reasonText } from "../../../lib/api";
import { getter, key } from "../../../lib/query";
import { requestStepUpToken } from "../../../lib/stepUp";
import { usePatientSearch } from "../../../lib/usePatientSearch";
import {
  CATEGORIES, MODES, VIEWER_ORDER, cellChoice, invalidPolicy, loosens, policyChanged, ruleFor, sameCells, setCell, setViewers,
  type Cell, type CellChoice, type Full, type Policy, type Rule, type Simulation, type Viewers,
} from "./accessPolicy";
import styles from "./access.module.css";

type Dept = { id: string; name: string; active: boolean };
type StaffRow = { id: string; name: string };
const STEP_UP_TARGET = "access-policy";

export default function AccessPage() {
  return (
    <AccessGate permission="setup:edit" surface="Privacy & access">
      <main><Body /></main>
    </AccessGate>
  );
}

function Body() {
  const t = useTranslations("common.accessPolicy");
  const q = useQuery({ queryKey: key("access-policy"), queryFn: getter<Full>("/settings/privacy/access-policy") });
  const deps = useQuery({ queryKey: key("departments"), queryFn: getter<Dept[]>("/departments") });
  if (q.isPending || deps.isPending) return <Skeleton rows={4} label={t("loading")} />;
  if (q.isError || deps.isError) return <ErrorState message={t("loadFailed")} onRetry={() => { void q.refetch(); void deps.refetch(); }} />;
  return (
    <>
      <h1>{t("title")}</h1>
      <p className={styles.muted}>{t("lead")}</p>
      <Editor data={q.data} departments={deps.data.filter((d) => d.active)} />
      <Simulator />
    </>
  );
}

function Editor({ data, departments }: { data: Full; departments: Dept[] }) {
  const t = useTranslations("common.accessPolicy");
  const qc = useQueryClient();
  const [policy, setPolicy] = useState<Policy>(data.policy);
  const [cells, setCells] = useState<Cell[]>(data.cells);
  const [rules, setRules] = useState<Rule[]>(data.rules);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);
  const [dirty, setDirty] = useState(false); // after a save the form shows the server's answer; before, the owner's edits
  const bad = invalidPolicy(policy);
  const codeOk = /^\d{6}$/.test(code);

  async function save(path: string, body: unknown) {
    if (busy || !codeOk) return;
    setBusy(true); setError(null); setSaved(false);
    try {
      const token = await requestStepUpToken(code, STEP_UP_TARGET); // single use: one code per save
      if ("error" in token) { setError(token.error); return; }
      const r = await api.put<Full>(path, body, { headers: { "X-Step-Up-Token": token.token, "If-Match": String(data.policy.policyVersion) } });
      qc.setQueryData(key("access-policy"), r);
      setPolicy(r.policy); setCells(r.cells); setRules(r.rules); setCode(""); setDirty(false); setSaved(true);
    } catch (e) {
      setError(reasonText(e, t("saveFailed")));
    } finally {
      setBusy(false);
    }
  }
  const edit = () => { setSaved(false); setDirty(true); };
  const codeField = (
    <label className={styles.field}>
      <span>{t("code")}</span>
      <input className={styles.input} inputMode="numeric" maxLength={6} autoComplete="one-time-code" value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} />
    </label>
  );
  const saveBtn = (on: boolean, path: string, body: unknown) => (
    <button type="button" className={styles.btn} disabled={!on || !codeOk || busy} onClick={() => void save(path, body)}>{busy ? t("saving") : t("save")}</button>
  );

  return (
    <>
      {saved && <div className={styles.notice} role="status">{t("saved")}</div>}
      {error && <div className={styles.error} role="alert">{error}</div>}
      <section className={styles.card} aria-labelledby="ap-mode">
        <h2 id="ap-mode" className={styles.h3}>{t("mode.title")}</h2>
        <fieldset className={styles.fieldset}>
          <legend className={styles.legend}>{t("mode.legend")}</legend>
          {MODES.map((m) => (
            <label key={m} className={styles.check}>
              <input type="radio" name="mode" checked={policy.visibilityMode === m} onChange={() => { setPolicy({ ...policy, visibilityMode: m }); edit(); }} /> {t(`mode.${m}`)}
            </label>
          ))}
        </fieldset>
        <label className={styles.check}>
          <input type="checkbox" checked={policy.doctorOwnPatientsDefault} onChange={(e) => { setPolicy({ ...policy, doctorOwnPatientsDefault: e.target.checked }); edit(); }} /> {t("ownPatients")}
        </label>
        <fieldset className={styles.fieldset}>
          <legend className={styles.legend}>{t("emergency.title")}</legend>
          <label className={styles.field}><span>{t("emergency.roles")}</span>
            <input className={styles.input} value={policy.breakGlassRoles.join(", ")} onChange={(e) => { setPolicy({ ...policy, breakGlassRoles: e.target.value.split(",").map((s) => s.trim()).filter(Boolean) }); edit(); }} /></label>
          <label className={styles.field}><span>{t("emergency.minutes")}</span>
            <input className={styles.input} type="number" min={5} max={120} value={policy.breakGlassMinutes} onChange={(e) => { setPolicy({ ...policy, breakGlassMinutes: Number(e.target.value) }); edit(); }} /></label>
          <label className={styles.field}><span>{t("sharing.approver")}</span>
            <input className={styles.input} value={policy.exchangeApproverFallback} onChange={(e) => { setPolicy({ ...policy, exchangeApproverFallback: e.target.value }); edit(); }} /></label>
          <label className={styles.field}><span>{t("sharing.sla")}</span>
            <input className={styles.input} type="number" min={15} max={10080} value={policy.approvalSlaMinutes} onChange={(e) => { setPolicy({ ...policy, approvalSlaMinutes: Number(e.target.value) }); edit(); }} /></label>
        </fieldset>
        {bad && <div className={styles.error} role="alert">{t(`invalid.${bad}`)}</div>}
        <div className={styles.actions}>{codeField}{saveBtn(!bad && policyChanged(policy, data.policy), "/settings/privacy/access-policy", policy)}</div>
      </section>

      <section className={styles.card} aria-labelledby="ap-matrix">
        <h2 id="ap-matrix" className={styles.h3}>{t("matrix.title")}</h2>
        <p className={styles.muted}>{t("matrix.lead")}</p>
        {departments.length < 2 ? <EmptyState title={t("matrix.empty")} /> : (
          <table className={styles.table}>
            <thead><tr><th scope="col">{t("matrix.viewer")}</th>{departments.map((s) => <th key={s.id} scope="col">{s.name}</th>)}</tr></thead>
            <tbody>
              {departments.map((v) => (
                <tr key={v.id}>
                  <th scope="row">{v.name}</th>
                  {departments.map((s) => v.id === s.id ? <td key={s.id}>-</td> : (
                    <td key={s.id}>
                      <select className={styles.input} aria-label={`${v.name} / ${s.name}`} value={cellChoice(cells, v.id, s.id)}
                        onChange={(e) => { setCells(setCell(cells, v.id, s.id, e.target.value as CellChoice)); edit(); }}>
                        <option value="default">{t("matrix.default")}</option><option value="allow">{t("matrix.allow")}</option><option value="deny">{t("matrix.deny")}</option>
                      </select>
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        )}
        <p className={styles.locked}>{t("matrix.locked")}</p>
        <div className={styles.actions}>{codeField}{saveBtn(!sameCells(cells, data.cells), "/settings/privacy/department-visibility", { cells })}</div>
      </section>

      <section className={styles.card} aria-labelledby="ap-sens">
        <h2 id="ap-sens" className={styles.h3}>{t("sensitive.title")}</h2>
        <p className={styles.muted}>{t("sensitive.lead")}</p>
        <table className={styles.table}>
          <tbody>
            {CATEGORIES.map((c) => {
              const stored = ruleFor(data.rules, c).viewers;
              return (
                <tr key={c}>
                  <th scope="row">{t(`sensitive.category.${c}`)} <span className={styles.locked} title={t("sensitive.lock")}>{t("sensitive.platform")}</span></th>
                  <td>
                    <select className={styles.input} aria-label={t(`sensitive.category.${c}`)} value={ruleFor(rules, c).viewers}
                      onChange={(e) => { setRules(setViewers(rules, c, e.target.value as Viewers)); edit(); }}>
                      {VIEWER_ORDER.filter((v) => !loosens(stored, v)).map((v) => <option key={v} value={v}>{t(`sensitive.viewers.${v}`)}</option>)}
                    </select>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        <div className={styles.actions}>{codeField}{saveBtn(dirty && JSON.stringify(rules) !== JSON.stringify(data.rules), "/settings/privacy/sensitive-categories", { rules })}</div>
      </section>
    </>
  );
}

function Simulator() {
  const t = useTranslations("common.accessPolicy.simulator");
  const staff = useQuery({ queryKey: key("staff-picker"), queryFn: getter<{ data: StaffRow[] }>("/staff?limit=50") });
  const [staffId, setStaffId] = useState("");
  const [term, setTerm] = useState("");
  const [patient, setPatient] = useState<{ id: string; name: string } | null>(null);
  const hits = usePatientSearch(term, 8);
  const [res, setRes] = useState<Simulation | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  async function run() {
    if (!staffId || !patient || busy) return;
    setBusy(true); setError(null); setRes(null);
    try { setRes(await api.post<Simulation>("/settings/privacy/simulate", { staffId, patientId: patient.id })); }
    catch (e) { setError(reasonText(e, t("failed"))); } finally { setBusy(false); }
  }
  return (
    <section className={styles.card} aria-labelledby="ap-sim" data-testid="access-simulator">
      <h2 id="ap-sim" className={styles.h3}>{t("title")}</h2>
      <p className={styles.muted}>{t("lead")}</p>
      {staff.isPending ? <Skeleton rows={2} label={t("loading")} /> : staff.isError ? <ErrorState message={t("loadFailed")} onRetry={() => void staff.refetch()} /> : (
        <div className={styles.fieldset}>
          <label className={styles.field}><span>{t("staff")}</span>
            <select className={styles.input} value={staffId} onChange={(e) => { setStaffId(e.target.value); setRes(null); }}>
              <option value="">{t("pickStaff")}</option>
              {staff.data.data.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
            </select></label>
          <div className={styles.field}><label htmlFor="sim-patient">{t("patient")}</label>
            {patient ? (
              <div className={styles.check}>{patient.name} <button type="button" className={styles.btn} onClick={() => { setPatient(null); setRes(null); }}>{t("change")}</button></div>
            ) : (
              <>
                <input id="sim-patient" className={styles.input} value={term} placeholder={t("searchPatient")} onChange={(e) => setTerm(e.target.value)} />
                {hits.failed && <div className={styles.error} role="alert">{t("loadFailed")}</div>}
                {hits.empty && <p className={styles.muted}>{t("noPatient")}</p>}
                {hits.results.length > 0 && (
                  <ul className={styles.list}>{hits.results.map((p) => <li key={p.id}><button type="button" onClick={() => setPatient({ id: p.id, name: p.name })}>{p.name} ({p.mrn})</button></li>)}</ul>
                )}
              </>
            )}</div>
          <button type="button" className={styles.btn} disabled={!staffId || !patient || busy} onClick={() => void run()}>{busy ? t("checking") : t("check")}</button>
        </div>
      )}
      {error && <div className={styles.error} role="alert">{error}</div>}
      {res && (
        <div className={styles.result} role="status">
          <strong>{res.decision === "Permit" ? t("permit") : t("deny")}</strong>
          <p>{res.explanation}</p>
          <p className={styles.muted}>{t("policy")}: {res.determiningPolicies.join(", ")}</p>
        </div>
      )}
    </section>
  );
}
