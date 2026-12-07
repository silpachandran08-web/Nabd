"use client";

import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import styles from "../billing.module.css";
import { api, reasonText } from "../../../lib/api";
import { getter, key } from "../../../lib/query";
import { can } from "../../../lib/permissions";
import { useHasMounted } from "../../../lib/useHasMounted";
import { buildSettlement, formatMinor, isOpen, isQueried, leftOf, pendingDeductions, type ClaimDetail, type SettlementForm } from "./claimsModel";

const EMPTY: SettlementForm = { ref: "", paid: "", deduction: "", reasonCode: "", reason: "" };

/** One claim: timeline (insurer queries and the desk's answers), deductions waiting for a decision, and the actions the role and status allow (absent, not disabled). */
export default function ClaimPanel({ claimId, onChanged }: { claimId: string; onChanged: () => void }) {
  const t = useTranslations("billing.claims");
  const mounted = useHasMounted();
  const q = useQuery({ queryKey: key("insurance-claim", { claimId }), queryFn: getter<ClaimDetail>(`/insurance/claims/${claimId}`) });
  const [form, setForm] = useState<SettlementForm>(EMPTY);
  const [reply, setReply] = useState("");
  const [msg, setMsg] = useState<{ text: string; bad: boolean } | null>(null);
  const [busy, setBusy] = useState(false);

  if (q.isPending) return <div className={styles.countBox}><span className={styles.state}>{t("loading")}</span></div>;
  if (q.isError) return <div className={styles.countBox}><span className={styles.state} role="alert">{t("loadFailed")}</span> <button type="button" className={styles.btnTapAlt} onClick={() => void q.refetch()}>{t("retry")}</button></div>;
  const c = q.data.claim;
  const edit = mounted && can("insurance:edit");

  async function run(call: () => Promise<unknown>, done: string) {
    setBusy(true);
    setMsg(null);
    try {
      await call();
      setMsg({ text: done, bad: false });
      setForm(EMPTY);
      setReply("");
      void q.refetch();
      onChanged();
    } catch (e) {
      setMsg({ text: reasonText(e, t("actionFailed")), bad: true });
    } finally {
      setBusy(false);
    }
  }

  function post() {
    const r = buildSettlement(form, c.currency, leftOf(c));
    if ("problem" in r) { setMsg({ text: t(`problem.${r.problem}`), bad: true }); return; }
    void run(() => api.post(`/insurance/claims/${claimId}/settlements`, r.body), t("settled"));
  }

  return (
    <div className={styles.countBox}>
      {c.failureReason && <div className={styles.error} role="alert">{t("scrubFailed", { reason: c.failureReason })}</div>}
      <span className={styles.countLabel}>{t("timeline")}</span>
      <ul>
        {q.data.events.map((e) => (
          <li key={e.id} className={styles.rowSub}>
            {new Date(e.createdAt).toLocaleString("en-GB")} · {t(`event.${e.kind}`)}{e.toStatus ? ` → ${t(`status.${e.toStatus}`)}` : ""}{e.message ? ` · ${e.message}` : ""}
          </li>
        ))}
      </ul>
      {pendingDeductions(q.data.deductions).length > 0 && (
        <>
          <span className={styles.countLabel}>{t("pendingDecision")}</span>
          <ul>
            {pendingDeductions(q.data.deductions).map((d) => (
              <li key={d.id} className={styles.rowSub}>{formatMinor(d.amountMinor, c.currency)} · {d.reasonCode}{d.reason ? ` · ${d.reason}` : ""}</li>
            ))}
          </ul>
        </>
      )}
      {msg && <div className={msg.bad ? styles.error : styles.state} role={msg.bad ? "alert" : "status"}>{msg.text}</div>}
      {edit && isQueried(c.status) && (
        <div className={styles.countRow}>
          <input className={styles.inputTall} aria-label={t("replyLabel")} value={reply} maxLength={2000} onChange={(e) => setReply(e.target.value)} />
          <button type="button" className={styles.btnTap} disabled={busy || reply.trim() === ""}
            onClick={() => void run(() => api.post(`/insurance/claims/${claimId}/query-reply`, { message: reply.trim() }), t("replied"))}>{t("reply")}</button>
        </div>
      )}
      {edit && isOpen(c.status) && (
        <>
          <span className={styles.countLabel}>{t("postSettlement", { left: formatMinor(leftOf(c), c.currency) })}</span>
          <div className={styles.countRow}>
            <input className={styles.inputTall} aria-label={t("field.ref")} placeholder={t("field.ref")} value={form.ref} onChange={(e) => setForm({ ...form, ref: e.target.value })} />
            <input className={styles.inputTall} inputMode="decimal" aria-label={t("field.paid")} placeholder={t("field.paid")} value={form.paid} onChange={(e) => setForm({ ...form, paid: e.target.value })} />
            <input className={styles.inputTall} inputMode="decimal" aria-label={t("field.deduction")} placeholder={t("field.deduction")} value={form.deduction} onChange={(e) => setForm({ ...form, deduction: e.target.value })} />
            <input className={styles.inputTall} aria-label={t("field.reasonCode")} placeholder={t("field.reasonCode")} value={form.reasonCode} onChange={(e) => setForm({ ...form, reasonCode: e.target.value })} />
            <input className={styles.inputTall} aria-label={t("field.reason")} placeholder={t("field.reason")} value={form.reason} onChange={(e) => setForm({ ...form, reason: e.target.value })} />
            <button type="button" className={styles.btnTap} disabled={busy} onClick={post}>{t("post")}</button>
          </div>
          <div className={styles.countRow}>
            <button type="button" className={styles.btnTapAlt} disabled={busy} onClick={() => void run(() => api.post(`/insurance/claims/${claimId}/sync`, {}), t("synced"))}>{t("sync")}</button>
          </div>
        </>
      )}
      {edit && (c.status === "scrub_failed") && (
        <button type="button" className={styles.btnTap} disabled={busy}
          onClick={() => void run(() => api.post("/insurance/claims", { invoiceId: c.invoiceId }), t("resent"))}>{t("resend")}</button>
      )}
    </div>
  );
}
