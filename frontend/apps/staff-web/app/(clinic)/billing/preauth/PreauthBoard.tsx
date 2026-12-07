"use client";

import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import { formatNumber } from "@nabd/i18n";
import Link from "next/link";
import billing from "../billing.module.css";
import styles from "./preauth.module.css";
import { api } from "../../../lib/api";
import { getter, key } from "../../../lib/query";
import { can } from "../../../lib/permissions";
import { useHasMounted } from "../../../lib/useHasMounted";
import { insuranceOff, type Coverage } from "../../../lib/insurance";
import { useEntitlementsStatus } from "../../../lib/entitlements";
import { DOC_LABEL, type ClinicalDocument } from "../../../components/consult/documents";
import {
  EMPTY_FORM, STATUSES, countByStatus, parseProcedures, isApproved, outsidePackage, preauthErrorKey, slaState, statusTone, toRequest, validateForm, validAmount, major,
  type Preauth, type PreauthDetail, type PreauthForm, type PreauthList,
} from "../../../lib/preauth";

const money = (minor: number, currency: string) => `${currency} ${formatNumber(major(minor, currency), { min: 2, max: 2 })}`;

/**
 * FIN-037 billing.preauth: pre-authorisations by status with the insurer's decision-time timer, one request's detail (documents, the
 * insurer's question and the desk's answer, enhancements with the cumulative approved amount, the patient share estimate), and a
 * new request raised from a visit. Reading needs insurance:view; the controls that change anything need insurance:edit and are absent without it.
 */
export default function PreauthBoard({ visitId }: { visitId: string | null }) {
  const t = useTranslations("billing.preauth");
  const mounted = useHasMounted();
  const { ent, settled } = useEntitlementsStatus();
  const qc = useQueryClient();
  const [status, setStatus] = useState("");
  const [selected, setSelected] = useState<string | null>(null);
  const canView = mounted && can("insurance:view");
  const enabled = canView && settled && !insuranceOff(ent);
  const list = useQuery({ queryKey: key("preauth-list", { status }), queryFn: getter<PreauthList>(`/insurance/preauths${status ? `?status=${status}` : ""}`), enabled, refetchInterval: 15000 });
  const all = useQuery({ queryKey: key("preauth-list", { status: "" }), queryFn: getter<PreauthList>("/insurance/preauths"), enabled: enabled && status !== "" });
  const refresh = () => { void qc.invalidateQueries({ queryKey: key("preauth-list") }); void qc.invalidateQueries({ queryKey: key("preauth-detail") }); };

  if (!mounted || !settled) return null;
  if (!canView || insuranceOff(ent)) return <div className={billing.state} role="status">{t("noAccess")}</div>;
  const counts = countByStatus((status ? all.data?.items : list.data?.items) ?? []);

  return (
    <div>
      <div className={billing.headerActions}>
        <h1 className={billing.title}>{t("title")}</h1>
        <Link className={billing.btn} href="/billing">{t("back")}</Link>
      </div>
      {visitId && can("insurance:edit") && <NewPreauth visitId={visitId} onCreated={(id) => { setSelected(id); refresh(); }} />}
      <div className={styles.chips} role="group" aria-label={t("filter")}>
        {["", ...STATUSES].map((s) => (
          <button key={s || "all"} type="button" aria-pressed={status === s} className={status === s ? billing.btnTap : billing.btn} onClick={() => setStatus(s)}>
            {s ? t(`status.${s}`) : t("all")}{s && counts[s] ? ` (${counts[s]})` : ""}
          </button>
        ))}
      </div>
      <div className={styles.layout}>
        <div className={billing.card}>
          {list.isPending ? <div className={billing.line}><span className={billing.state}>{t("loading")}</span></div>
            : list.isError ? <div className={billing.line}><span className={billing.state} role="alert">{t("loadFailed")}</span>
              <button type="button" className={billing.btnTap} onClick={() => void list.refetch()}>{t("retry")}</button></div>
            : list.data.items.length === 0 ? <div className={billing.line}><span className={billing.state}>{t("empty")}</span></div>
            : list.data.items.map((p) => <Row key={p.id} p={p} asOf={Date.parse(list.data.asOf)} current={selected === p.id} onOpen={() => setSelected(p.id)} />)}
        </div>
        {selected ? <Detail id={selected} onChanged={refresh} onClose={() => setSelected(null)} /> : <div className={billing.state}>{t("pick")}</div>}
      </div>
    </div>
  );
}

function Row({ p, asOf, current, onOpen }: { p: Preauth; asOf: number; current: boolean; onOpen: () => void }) {
  const t = useTranslations("billing.preauth");
  const sla = slaState(p, asOf);
  return (
    <button type="button" className={styles.row} aria-current={current} onClick={onOpen}>
      <span>
        <span className={billing.rowName}>{p.patientName ?? t("unknownPatient")}{p.parentId ? ` · ${t("enhancement")}` : ""}</span>
        <span className={billing.rowSub}>
          {p.payerName} · {money(p.requestedMinor, p.currency)}{p.approvedMinor != null ? ` → ${money(p.approvedMinor, p.currency)}` : ""}
          {sla.kind === "left" ? ` · ${t("sla.left", { minutes: sla.minutes })}` : sla.kind === "late" ? ` · ${t("sla.late", { minutes: sla.minutes })}` : ""}
        </span>
      </span>
      <span className={`${styles.pill} ${styles[statusTone(p.status)]}`}>{t(`status.${p.status}`)}</span>
    </button>
  );
}

function Detail({ id, onChanged, onClose }: { id: string; onChanged: () => void; onClose: () => void }) {
  const t = useTranslations("billing.preauth");
  const q = useQuery({ queryKey: key("preauth-detail", { id }), queryFn: getter<PreauthDetail>(`/insurance/preauths/${id}`), refetchInterval: 15000 });
  const [answer, setAnswer] = useState("");
  const [extra, setExtra] = useState("");
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ text: string; bad: boolean } | null>(null);
  const edit = can("insurance:edit");

  if (q.isPending) return <div className={billing.state}>{t("loading")}</div>;
  if (q.isError) return <div className={billing.card}><div className={billing.line}><span className={billing.state} role="alert">{t("loadFailed")}</span>
    <button type="button" className={billing.btnTap} onClick={() => void q.refetch()}>{t("retry")}</button></div></div>;
  const d = q.data;
  const p = d.preauth;
  const asOf = Date.parse(d.asOf);
  const sla = slaState(p, asOf);
  const hasOpenChild = d.enhancements.some((e) => ["draft", "submitted", "queried"].includes(e.status));
  const outside = outsidePackage(p.procedures);

  async function run(call: () => Promise<unknown>, done: string) {
    if (busy) return;
    setBusy(true);
    setMsg(null);
    try {
      await call();
      setMsg({ text: done, bad: false });
      onChanged();
    } catch (e) {
      setMsg({ text: t(`errors.${preauthErrorKey(e)}`), bad: true });
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className={billing.card} aria-busy={busy}>
      <div className={billing.cardHead}>
        <span>{p.patientName ?? t("unknownPatient")} · {p.payerName}</span>
        <button type="button" className={billing.btn} onClick={onClose}>{t("close")}</button>
      </div>
      <div className={styles.section}>
        <div><span className={`${styles.pill} ${styles[statusTone(p.status)]}`}>{t(`status.${p.status}`)}</span>{p.externalRef ? ` · ${t("reference", { ref: p.externalRef })}` : ""}</div>
        <div>{t("requested", { amount: money(p.requestedMinor, p.currency) })}{p.approvedMinor != null ? ` · ${t("approved", { amount: money(p.approvedMinor, p.currency) })}` : ""}</div>
        {isApproved(p.status) && d.patientShareEstimateMinor != null && (
          <div>{t("cumulative", { approved: money(d.cumulativeApprovedMinor, p.currency), requested: money(d.cumulativeRequestedMinor, p.currency) })} · {t("patientShare", { amount: money(d.patientShareEstimateMinor, p.currency) })}</div>
        )}
        {p.status === "rejected" && p.patientShareEstimateMinor != null && <div>{t("patientShare", { amount: money(p.patientShareEstimateMinor, p.currency) })}</div>}
        {sla.kind !== "none" && <div className={sla.kind === "late" ? styles.flag : undefined} role="status">{t(sla.kind === "late" ? "sla.late" : "sla.left", { minutes: sla.minutes })}</div>}
        {p.status === "draft" && <div className={styles.note}>{p.lastError ? t("queuedError", { attempts: p.attempts }) : t("queued")}</div>}
      </div>
      <div className={styles.section}>
        <h3 className={styles.h}>{t("procedures")}</h3>
        {p.procedures.map((x, i) => (
          <div key={i}>{x.code ? `${x.code} · ` : ""}{x.description}
            {x.inPackage === true && <span className={styles.note}> · {t("inPackage", { name: x.packageName ?? "" })}</span>}
            {x.inPackage === false && <span className={styles.flag}> · {t("outsidePackage")}</span>}</div>
        ))}
        {outside.length > 0 && <div className={styles.flag} role="alert">{t("outsideWarning", { count: outside.length })}</div>}
        <div className={styles.note}>{t("diagnosis", { codes: p.diagnosisCodes.join(", ") })} · {t("documents", { count: p.documentIds.length })}</div>
      </div>
      {p.status === "queried" && (
        <div className={styles.section}>
          <h3 className={styles.h}>{t("query.title")}</h3>
          <div className={styles.query}>{p.queryText}</div>
          {edit && (
            <>
              <label className={styles.field}>{t("query.answer")}
                <textarea className={styles.textarea} value={answer} maxLength={2000} onChange={(e) => setAnswer(e.target.value)} /></label>
              <button type="button" className={billing.btnTap} disabled={busy || !answer.trim()} onClick={() => void run(async () => { await api.post(`/insurance/preauths/${id}/query-responses`, { text: answer.trim() }); setAnswer(""); }, t("query.sent"))}>{t("query.send")}</button>
            </>
          )}
        </div>
      )}
      {edit && isApproved(p.status) && !p.parentId && !hasOpenChild && (
        <div className={styles.section}>
          <h3 className={styles.h}>{t("enhance.title")}</h3>
          <label className={styles.field}>{t("enhance.amount", { currency: p.currency })}
            <input className={styles.input} inputMode="decimal" value={extra} onChange={(e) => setExtra(e.target.value)} /></label>
          <label className={styles.field}>{t("enhance.reason")}
            <textarea className={styles.textarea} value={reason} maxLength={1000} onChange={(e) => setReason(e.target.value)} /></label>
          <button type="button" className={billing.btnTap} disabled={busy || !validAmount(extra) || !reason.trim()}
            onClick={() => void run(async () => { await api.post(`/insurance/preauths/${id}/enhancements`, { additionalAmount: extra.trim(), reason: reason.trim() }); setExtra(""); setReason(""); }, t("enhance.sent"))}>{t("enhance.send")}</button>
        </div>
      )}
      {d.enhancements.length > 0 && (
        <div className={styles.section}>
          <h3 className={styles.h}>{t("enhancements")}</h3>
          {d.enhancements.map((e) => (
            <div key={e.id}>{money(e.requestedMinor, e.currency)}{e.approvedMinor != null ? ` → ${money(e.approvedMinor, e.currency)}` : ""} · {t(`status.${e.status}`)}{e.reason ? ` · ${e.reason}` : ""}</div>
          ))}
        </div>
      )}
      <div className={styles.section}>
        <h3 className={styles.h}>{t("timeline")}</h3>
        <ul className={styles.timeline}>
          {d.events.map((e) => (
            <li key={e.id}>{new Date(e.createdAt).toLocaleString("en-GB")} · {t.has(`event.${e.kind}`) ? t(`event.${e.kind}`) : e.kind}{e.message ? ` · ${e.message}` : ""}</li>
          ))}
        </ul>
      </div>
      {edit && p.status === "draft" && !p.externalRef && (
        <div className={styles.section}>
          <button type="button" className={billing.btn} disabled={busy} onClick={() => void run(() => api.post(`/insurance/preauths/${id}/cancel`, {}), t("cancelled"))}>{t("cancel")}</button>
        </div>
      )}
      {msg && <div className={msg.bad ? styles.err : billing.state} role={msg.bad ? "alert" : "status"}>{msg.text}</div>}
    </div>
  );
}

function NewPreauth({ visitId, onCreated }: { visitId: string; onCreated: (id: string) => void }) {
  const t = useTranslations("billing.preauth");
  const cover = useQuery({ queryKey: key("visit-coverage", { id: visitId }), queryFn: getter<Coverage>(`/insurance/visits/${visitId}/coverage`) });
  const mayDocs = can("clinical:view");
  const docs = useQuery({ queryKey: key("visit-documents", { id: visitId }), queryFn: getter<ClinicalDocument[]>(`/clinical/visits/${visitId}/documents`), enabled: mayDocs });
  const [f, setF] = useState<PreauthForm>(EMPTY_FORM);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [warn, setWarn] = useState<string[]>([]);
  const [outside, setOutside] = useState<string[]>([]);
  const set = (patch: Partial<PreauthForm>) => setF((x) => ({ ...x, ...patch }));

  /** Government-scheme payers: lines outside the payer's package list are flagged before anything is sent (the check changes nothing). */
  async function checkPackages(next: PreauthForm) {
    const procedures = parseProcedures(next.procedures);
    if (!next.policyId || procedures.length === 0) { setOutside([]); return; }
    try {
      const r = await api.post<{ outsidePackage: string[] }>("/insurance/preauths/package-check", { policyId: next.policyId, procedures });
      setOutside(r.outsidePackage ?? []);
    } catch {
      setOutside([]); // the server checks again at submission; a failed preview must not block the form
    }
  }

  if (cover.isPending) return <div className={billing.state}>{t("loading")}</div>;
  if (cover.isError) return <div className={billing.state} role="alert">{t("loadFailed")}</div>;
  const usable = cover.data.policies.filter((p) => !p.warning);
  const problems = validateForm(f);

  async function submit() {
    if (busy || problems.length) return;
    setBusy(true);
    setError(null);
    try {
      const r = await api.post<{ preauthId: string; outsidePackage: string[] }>("/insurance/preauths", toRequest(visitId, f));
      setWarn(r.outsidePackage ?? []);
      setF(EMPTY_FORM);
      onCreated(r.preauthId);
    } catch (e) {
      setError(t(`errors.${preauthErrorKey(e)}`));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className={billing.card} aria-label={t("form.title")} aria-busy={busy}>
      <div className={billing.cardHead}>{t("form.title")}</div>
      <div className={styles.section}>
        {usable.length === 0 ? <div className={styles.flag} role="status">{t("form.noPolicy")}</div> : (
          <>
            <label className={styles.field}>{t("form.policy")}
              <select className={styles.select} value={f.policyId} onChange={(e) => { set({ policyId: e.target.value }); void checkPackages({ ...f, policyId: e.target.value }); }}>
                <option value="">{t("form.pickPolicy")}</option>
                {usable.map((p) => <option key={p.id} value={p.id}>{p.payerName}{p.planName ? ` · ${p.planName}` : ""} · {p.memberIdMasked}</option>)}
              </select></label>
            <label className={styles.field}>{t("form.diagnosis")}
              <input className={styles.input} value={f.diagnosis} onChange={(e) => set({ diagnosis: e.target.value })} /></label>
            <label className={styles.field}>{t("form.procedures")}
              <textarea className={styles.textarea} value={f.procedures} onChange={(e) => set({ procedures: e.target.value })} onBlur={() => void checkPackages(f)} /></label>
            <div className={styles.note}>{t("form.proceduresHint")}</div>
            {outside.length > 0 && <div className={styles.flag} role="alert">{t("form.outsideBeforeSend", { codes: outside.join(", ") })}</div>}
            <label className={styles.field}>{t("form.amount")}
              <input className={styles.input} inputMode="decimal" value={f.amount} onChange={(e) => set({ amount: e.target.value })} /></label>
            <fieldset className={styles.field}>
              <legend>{t("form.documents")}</legend>
              {!mayDocs ? <span className={styles.note}>{t("form.docsNoAccess")}</span>
                : docs.isPending ? <span className={styles.note}>{t("loading")}</span>
                : docs.isError ? <span className={styles.err} role="alert">{t("form.docsFailed")}</span>
                : docs.data.length === 0 ? <span className={styles.note}>{t("form.docsEmpty")}</span>
                : docs.data.map((d) => (
                  <label key={d.id} className={styles.check}>
                    <input type="checkbox" checked={f.documentIds.includes(d.id)} onChange={(e) => set({ documentIds: e.target.checked ? [...f.documentIds, d.id] : f.documentIds.filter((x) => x !== d.id) })} />
                    {DOC_LABEL[d.type]} · {new Date(d.updatedAt).toLocaleDateString("en-GB")}
                  </label>
                ))}
            </fieldset>
            {f.policyId && problems.length > 0 && <div className={styles.note}>{problems.map((k) => t(`form.errors.${k}`)).join(" · ")}</div>}
            <button type="button" className={billing.btnTap} disabled={busy || problems.length > 0} onClick={() => void submit()}>{busy ? t("form.sending") : t("form.send")}</button>
          </>
        )}
        {warn.length > 0 && <div className={styles.flag} role="alert">{t("outsideWarning", { count: warn.length })}</div>}
        {error && <div className={styles.err} role="alert">{error}</div>}
      </div>
    </section>
  );
}
