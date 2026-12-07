"use client";

// PHL-058: referral volumes for the lab (orders, tests, revenue per referring doctor for a month, CSV) and, per doctor, whether
// released reports are sent to them by a secure link. Without lab:export the screen is the no-access state.
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "../../(clinic)/setup/setup.module.css";
import lab from "./lab.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import { getPermissions } from "../../lib/session";
import { amt, monthRange, referralsCsv, sharingBody, type ReferralReport, type ReferralRow } from "../../lib/labReferrals";

const thisMonth = () => { const d = new Date(); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}`; };

function Sharing({ row, onSaved }: { row: ReferralRow; onSaved: () => void }) {
  const t = useTranslations("shell.lab.referrals");
  const [on, setOn] = useState(row.shareReports);
  const [email, setEmail] = useState(row.email ?? "");
  const [phone, setPhone] = useState(row.phone ?? "");
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  async function save() {
    const body = sharingBody(on, email, phone);
    if (!body) { setMsg(t("needContact")); return; }
    setBusy(true); setMsg(null);
    try { await api.put(`/lab/referring-doctors/${row.doctorId}/sharing`, body); setMsg(t("saved")); onSaved(); }
    catch (e) { setMsg(errorText(e, t("saveFailed"))); }
    finally { setBusy(false); }
  }
  return (
    <div className={lab.cell}>
      <label><input type="checkbox" checked={on} onChange={(e) => setOn(e.target.checked)} /> {t("share")}</label>
      {on && (
        <>
          <input className={styles.input} type="email" aria-label={t("email")} placeholder={t("email")} value={email} maxLength={160} onChange={(e) => setEmail(e.target.value)} />
          <input className={styles.input} type="tel" aria-label={t("phone")} placeholder={t("phone")} value={phone} maxLength={20} onChange={(e) => setPhone(e.target.value)} />
        </>
      )}
      <button type="button" className={`${styles.btn} ${lab.target}`} disabled={busy} onClick={save}>{t("save")}</button>
      {msg && <span className={lab.sub} role="status">{msg}</span>}
    </div>
  );
}

export default function LabReferrals() {
  const t = useTranslations("shell.lab.referrals");
  const allowed = getPermissions().includes("lab:export");
  const [month, setMonth] = useState(thisMonth());
  const [data, setData] = useState<ReferralReport | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    const { from, to } = monthRange(month);
    try { setError(null); setData(await api.get<ReferralReport>(`/reports/lab/referrals?from=${from}&to=${to}`)); }
    catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [month, t]);
  useEffect(() => { if (allowed) void Promise.resolve().then(() => { setData(null); return load(); }); }, [allowed, load]);

  if (!allowed) return <main><EmptyState icon="shield" title={t("noAccess")} /></main>;

  function exportCsv() {
    if (!data) return;
    const url = URL.createObjectURL(new Blob([referralsCsv(data)], { type: "text/csv;charset=utf-8" }));
    const a = document.createElement("a");
    a.href = url; a.download = `lab-referrals-${month}.csv`; a.click();
    URL.revokeObjectURL(url);
  }

  return (
    <main>
      <h1>{t("title")}</h1>
      <div className={lab.bar}>
        <label htmlFor="lr-month">{t("month")}</label>
        <input id="lr-month" className={`${styles.input} ${lab.target}`} type="month" value={month} onChange={(e) => e.target.value && setMonth(e.target.value)} />
        {data && data.rows.length > 0 && <button type="button" className={`${styles.btn} ${lab.target}`} onClick={exportCsv}>{t("exportCsv")}</button>}
      </div>
      <p className={lab.sub}>{t("revenueNote")}</p>
      {error ? <ErrorState message={error} onRetry={load} />
        : !data ? <Skeleton rows={5} label={t("loading")} />
        : data.rows.length === 0 ? <EmptyState icon="inbox" title={t("empty")} hint={t("emptyHint")} />
        : (
          <table className={styles.table}>
            <thead><tr><th scope="col">{t("doctor")}</th><th scope="col">{t("orders")}</th><th scope="col">{t("tests")}</th><th scope="col">{t("revenue")}</th><th scope="col">{t("sharing")}</th></tr></thead>
            <tbody>
              {data.rows.map((r) => (
                <tr key={r.doctorId}>
                  <th scope="row">{r.regNo ? `${r.name} (${r.regNo})` : r.name}</th>
                  <td>{r.orders}</td><td>{r.tests}</td><td>{amt(r.revenue)}</td>
                  <td><Sharing row={r} onSaved={() => void load()} /></td>
                </tr>
              ))}
            </tbody>
            <tfoot><tr><th scope="row">{t("total")}</th><td>{data.totalOrders}</td><td>{data.totalTests}</td><td>{amt(data.totalRevenue)}</td><td /></tr></tfoot>
          </table>
        )}
    </main>
  );
}
