"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import styles from "../../(clinic)/setup/setup.module.css";
import { draftProblem, EMPTY_DRAFT, refOf, toDraft, toRequest, TRIGGER_TYPES, type Draft, type RecallRule } from "./recallRules";

// COM-053: the clinic's recall rules (what makes a patient due back). Everyone with setup:view reads; the add/edit/switch-off controls exist only with setup:edit.
export default function RecallRulesPanel() {
  const t = useTranslations("shell.recallRules");
  const canEdit = can("setup:edit");
  const [rules, setRules] = useState<RecallRule[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [editing, setEditing] = useState<string | "new" | null>(null);
  const [draft, setDraft] = useState<Draft>(EMPTY_DRAFT);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try { setRules(await api.get<RecallRule[]>("/setup/recall-rules")); }
    catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function run(work: () => Promise<unknown>, done: string) {
    setBusy(true); setMsg(null);
    try { await work(); setMsg(done); setEditing(null); await load(); }
    catch (e) { setMsg(errorText(e, t("saveFailed"))); }
    finally { setBusy(false); }
  }
  function save() {
    const p = draftProblem(draft);
    if (p) { setMsg(t(`problem.${p}`)); return; }
    void run(() => editing === "new" ? api.post("/setup/recall-rules", toRequest(draft)) : api.patch(`/setup/recall-rules/${editing}`, toRequest(draft)), t("saved"));
  }
  const field = (k: keyof Draft, label: string, props: { type?: string } = {}) => (
    <div className={styles.field}>
      <label className={styles.label} htmlFor={`rr-${k}`}>{label}</label>
      <input id={`rr-${k}`} className={styles.input} {...props} value={draft[k]} onChange={(e) => setDraft((d) => ({ ...d, [k]: e.target.value }))} />
    </div>
  );

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {error ? <ErrorState message={error} onRetry={() => void load()} />
        : rules === null ? <Skeleton rows={4} label={t("loading")} />
        : rules.length === 0 ? <EmptyState title={t("none")} />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">{t("col.name")}</th><th scope="col">{t("col.trigger")}</th><th scope="col">{t("col.interval")}</th><th scope="col">{t("col.callback")}</th><th scope="col">{t("col.max")}</th><th scope="col">{t("col.status")}</th>{canEdit && <th scope="col" />}</tr></thead>
              <tbody>
                {rules.map((r) => (
                  <tr key={r.id}>
                    <td>{r.name}</td>
                    <td>{t(`trigger.${r.trigger.type}`)}{refOf(r) ? `: ${refOf(r)}` : ""}</td>
                    <td>{r.intervalDays ?? t("fromSource")}</td>
                    <td>{r.callbackAfterDays}</td>
                    <td>{r.maxMessages}</td>
                    <td><span className={`${styles.pill} ${r.active ? styles.pillActive : styles.pillInactive}`}>{t(r.active ? "active" : "inactive")}</span></td>
                    {canEdit && (
                      <td>
                        <button className={styles.btn} style={{ minBlockSize: 44 }} disabled={busy} onClick={() => { setEditing(r.id); setDraft(toDraft(r)); setMsg(null); }}>{t("edit")}</button>{" "}
                        <button className={styles.btn} style={{ minBlockSize: 44 }} disabled={busy} onClick={() => void run(() => api.patch(`/setup/recall-rules/${r.id}`, { active: !r.active }), t("saved"))}>{t(r.active ? "switchOff" : "switchOn")}</button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      {canEdit && editing === null && rules !== null && !error && (
        <div className={styles.actions}><button className={styles.btnPrimary} style={{ minBlockSize: 44 }} onClick={() => { setEditing("new"); setDraft(EMPTY_DRAFT); setMsg(null); }}>{t("add")}</button></div>
      )}
      {canEdit && editing !== null && (
        <form onSubmit={(e) => { e.preventDefault(); save(); }}>
          <div className={styles.row}>
            {field("name", t("col.name"))}
            <div className={styles.field}>
              <label className={styles.label} htmlFor="rr-type">{t("col.trigger")}</label>
              <select id="rr-type" className={styles.select} value={draft.type} onChange={(e) => setDraft((d) => ({ ...d, type: e.target.value as Draft["type"] }))}>
                {TRIGGER_TYPES.map((x) => <option key={x} value={x}>{t(`trigger.${x}`)}</option>)}
              </select>
            </div>
            {field("ref", t(`ref.${draft.type}`))}
            {field("intervalDays", t("col.interval"), { type: "number" })}
            {field("callbackAfterDays", t("col.callback"), { type: "number" })}
            {field("maxMessages", t("col.max"), { type: "number" })}
          </div>
          <div className={styles.actions}>
            <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} disabled={busy} onClick={() => setEditing(null)}>{t("cancel")}</button>
            <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy}>{t("save")}</button>
          </div>
        </form>
      )}
      {msg && <div role="status" className={styles.hint}>{msg}</div>}
    </div>
  );
}
