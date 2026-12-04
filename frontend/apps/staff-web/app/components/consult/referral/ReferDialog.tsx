"use client";

import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import Dialog from "../../ui/Dialog";
import { Skeleton } from "../../ui/StateViews";
import { api, ApiError, intentKeys } from "../../../lib/api";
import { canSubmitReferral, referErrorKey, referralBody, REFERRAL_REASON_MAX, type ReferForm, type ReferResult } from "./referral";
import styles from "../consult.module.css";
import p from "../consultParts.module.css";

type Dept = { id: string; name: string };

// CLN-013: refer to another department, today (joins that queue on the same visit) or later (the desk books it).
export default function ReferDialog({ entry, onClose, onDone }: {
  entry: { id: string; departmentId: string }; onClose: () => void; onDone: (message: string) => void;
}) {
  const tx = useTranslations("consult.referral");
  const [depts, setDepts] = useState<Dept[] | null>(null);
  const [loadError, setLoadError] = useState(false);
  const [form, setForm] = useState<ReferForm>({ departmentId: "", when: "today", urgent: false, reason: "" });
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const keys = useRef(intentKeys());

  useEffect(() => {
    let live = true;
    api.get<Dept[]>("/departments")
      .then((all) => { if (live) setDepts(all.filter((d) => d.id !== entry.departmentId)); })
      .catch(() => { if (live) { setLoadError(true); setDepts([]); } });
    return () => { live = false; };
  }, [entry.departmentId]);

  async function submit() {
    if (!canSubmitReferral(form) || sending) return;
    setSending(true);
    setError(null);
    const body = referralBody(form);
    try {
      const r = await api.post<ReferResult>(`/clinical/visits/${entry.id}/referrals`, body, { idempotencyKey: keys.current.get("refer", body) });
      keys.current.done("refer");
      const dept = depts?.find((d) => d.id === form.departmentId)?.name ?? "";
      onDone(r.newQueueEntryId ? tx("doneToday", { token: r.tokenNumber ?? 0, department: dept }) : tx("doneLater"));
    } catch (e) {
      const k = e instanceof ApiError ? referErrorKey(e.status, { code: e.code ?? String(e.problem.code ?? ""), type: String(e.problem.type ?? "") }) : "failed";
      setError(tx(k));
      if (k === "noDoctor") setForm((f) => ({ ...f, when: "later" })); // the server suggested it
    } finally {
      setSending(false);
    }
  }

  return (
    <Dialog title={tx("dialogTitle")} onClose={onClose}>
      {depts === null ? <Skeleton rows={2} label={tx("loadingDepartments")} />
        : depts.length === 0 ? <p className={p.muted}>{loadError ? tx("couldNotLoad") : tx("noDepartments")}</p>
        : (
          <>
            <div className={styles.formRow}>
              <label className={styles.fieldLabel} htmlFor="refDept">{tx("department")}</label>
              <select id="refDept" className={styles.select} value={form.departmentId} onChange={(e) => setForm({ ...form, departmentId: e.target.value })}>
                <option value="">{tx("selectADepartment")}</option>
                {depts.map((d) => <option key={d.id} value={d.id}>{d.name}</option>)}
              </select>
            </div>
            <fieldset className={styles.formRow}>
              <legend className={styles.fieldLabel}>{tx("when")}</legend>
              {(["today", "later"] as const).map((w) => (
                <label key={w}><input type="radio" name="refWhen" checked={form.when === w} onChange={() => setForm({ ...form, when: w })} /> {tx(w)}</label>
              ))}
            </fieldset>
            <div className={styles.formRow}>
              <label><input type="checkbox" checked={form.urgent} onChange={(e) => setForm({ ...form, urgent: e.target.checked })} /> {tx("urgent")}</label>
            </div>
            <div className={styles.formRow}>
              <label className={styles.fieldLabel} htmlFor="refReason">{tx("reason")}</label>
              <textarea id="refReason" className={styles.select} rows={4} maxLength={REFERRAL_REASON_MAX} value={form.reason} onChange={(e) => setForm({ ...form, reason: e.target.value })} />
              <span className={p.muted}>{tx("reasonHint")}</span>
            </div>
          </>
        )}
      {error && <div className={`${p.notice} ${p.noticeDanger}`} role="alert">{error}</div>}
      <div className={p.dialogActions}>
        <button type="button" className={p.btn} onClick={onClose}>{tx("cancel")}</button>
        <button type="button" className={p.btnPrimary} onClick={() => void submit()} disabled={sending || !canSubmitReferral(form) || !depts?.length}>
          {sending ? tx("sending") : tx("send")}
        </button>
      </div>
    </Dialog>
  );
}
