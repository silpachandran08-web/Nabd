"use client";

import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import { formatNumber } from "@nabd/i18n";
import Link from "next/link";
import styles from "../billing.module.css";
import { api, reasonText } from "../../../lib/api";
import { getter, key } from "../../../lib/query";
import { can } from "../../../lib/permissions";
import { useHasMounted } from "../../../lib/useHasMounted";

type Row = { patientId: string; patientName: string; totalDue: number; oldestDays: number; bucket: string; invoiceNumbers: string[]; lastRemindedAt: string | null };
type Page = { items: Row[]; nextCursor: string | null };
type Settings = { autoRemindDays: number | null; leakageDigestEnabled: boolean };
const BUCKETS = ["", "0-7", "8-30", "31-90", "90+"] as const;

/** FIN-014 reception.billing: patients who owe money, ageing, one-tap reminder (billing:edit); the automation switches (billing:approve). */
export default function DuesPage() {
  const t = useTranslations("billing.dues");
  const mounted = useHasMounted();
  const [bucket, setBucket] = useState<string>("");
  const [msg, setMsg] = useState<{ text: string; bad: boolean } | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const q = useQuery({ queryKey: key("billing-dues", { bucket }), queryFn: getter<Page>(`/billing/dues${bucket ? `?bucket=${encodeURIComponent(bucket)}` : ""}`) });

  async function remind(r: Row) {
    setBusy(r.patientId);
    setMsg(null);
    try {
      await api.post(`/billing/dues/${r.patientId}/remind`, { channel: "whatsapp", includePaymentLink: false });
      setMsg({ text: t("sent", { name: r.patientName }), bad: false });
    } catch (e) {
      setMsg({ text: reasonText(e, t("sendFailed")), bad: true });
    } finally {
      setBusy(null);
      void q.refetch();
    }
  }

  return (
    <div>
      <div className={styles.headerActions}>
        <h1 className={styles.title}>{t("title")}</h1>
        <Link className={styles.btn} href="/billing">{t("back")}</Link>
      </div>
      <div className={styles.headerActions} role="group" aria-label={t("ageing")}>
        {BUCKETS.map((b) => (
          <button key={b || "all"} type="button" aria-pressed={bucket === b} className={bucket === b ? styles.btnTap : styles.btnTapAlt} onClick={() => setBucket(b)}>
            {b ? t("days", { range: b }) : t("all")}
          </button>
        ))}
      </div>
      {msg && <div className={msg.bad ? styles.error : styles.state} role={msg.bad ? "alert" : "status"}>{msg.text}</div>}
      <div className={styles.card}>
        {q.isPending ? <div className={styles.line}><span className={styles.state}>{t("loading")}</span></div>
          : q.isError ? <div className={styles.line}><span className={styles.state} role="alert">{t("loadFailed")}</span>
            <button type="button" className={styles.btnTapAlt} onClick={() => void q.refetch()}>{t("retry")}</button></div>
          : q.data.items.length === 0 ? <div className={styles.line}><span className={styles.state}>{t("empty")}</span></div>
          : q.data.items.map((r) => (
            <div key={r.patientId} className={styles.line}>
              <div className={styles.rowMain}>
                <div className={styles.rowName}>{r.patientName}</div>
                <div className={styles.rowSub}>
                  {t("owes", { amount: formatNumber(r.totalDue, { min: 2, max: 2 }), days: r.oldestDays, invoices: r.invoiceNumbers.join(", ") })}
                  {r.lastRemindedAt ? t("lastReminded", { when: new Date(r.lastRemindedAt).toLocaleDateString("en-GB") }) : ""}
                </div>
              </div>
              {can("billing:edit") && (
                <button type="button" className={styles.btnTap} disabled={busy !== null} onClick={() => void remind(r)}>{t("remind")}</button>
              )}
            </div>
          ))}
      </div>
      {mounted && can("billing:approve") && <Automation />}
    </div>
  );
}

function Automation() {
  const t = useTranslations("billing.dues");
  const q = useQuery({ queryKey: key("billing-dues-settings"), queryFn: getter<Settings>("/billing/dues/settings") });
  const [days, setDays] = useState<string | null>(null); // null = not edited yet: show the stored value
  const [digest, setDigest] = useState<boolean | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  if (q.isError) return <div className={styles.state} role="alert">{t("settingsLoadFailed")}</div>;
  if (q.isPending) return <div className={styles.state}>{t("loading")}</div>;
  const d = days ?? (q.data.autoRemindDays == null ? "" : String(q.data.autoRemindDays));
  const g = digest ?? q.data.leakageDigestEnabled;

  async function save() {
    const n = d.trim() === "" ? null : Number(d);
    if (n !== null && (!Number.isInteger(n) || n < 1 || n > 90)) { setMsg(t("daysInvalid")); return; }
    try {
      await api.put("/billing/dues/settings", { autoRemindDays: n, leakageDigestEnabled: g });
      setMsg(t("saved"));
      void q.refetch();
    } catch (e) {
      setMsg(reasonText(e, t("saveFailed")));
    }
  }

  return (
    <div className={styles.countBox}>
      <span className={styles.countLabel}>{t("automation")}</span>
      <div className={styles.countRow}>
        <input className={styles.inputTall} inputMode="numeric" aria-label={t("autoDays")} placeholder={t("autoDaysHint")} value={d} onChange={(e) => setDays(e.target.value)} />
        <label className={styles.rowSub}>
          <input type="checkbox" checked={g} onChange={(e) => setDigest(e.target.checked)} /> {t("leakageDigest")}
        </label>
        <button type="button" className={styles.btnTap} onClick={() => void save()}>{t("save")}</button>
      </div>
      {msg && <span className={styles.state} role="status">{msg}</span>}
    </div>
  );
}
