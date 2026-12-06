"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { formatMoney } from "@nabd/i18n/format";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import styles from "../../(clinic)/setup/setup.module.css";
import { monthOf, reportTotals, type RecallReport } from "./recallCallbacks";

// COM-055: recalls due, messaged, booked, conversion and revenue for a month, per rule or per doctor (reports:view).
export default function RecallResultsPanel() {
  const t = useTranslations("shell.recallResults");
  const [month, setMonth] = useState(() => monthOf(new Date()));
  const [groupBy, setGroupBy] = useState<"rule" | "doctor">("rule");
  const [report, setReport] = useState<RecallReport | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null); setReport(null);
    try { setReport(await api.get<RecallReport>(`/owner/reports/recalls?month=${month}&groupBy=${groupBy}`)); }
    catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [month, groupBy, t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const money = (minor: number) => (report?.currency ? formatMoney(minor, report.currency, { minor: true }) : String(minor / 100));
  const total = report ? reportTotals(report.rows) : null;

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      <div className={styles.row}>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="rr-month">{t("month")}</label>
          <input id="rr-month" className={styles.input} type="month" value={month} onChange={(e) => e.target.value && setMonth(e.target.value)} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="rr-group">{t("groupBy")}</label>
          <select id="rr-group" className={styles.select} value={groupBy} onChange={(e) => setGroupBy(e.target.value as "rule" | "doctor")}>
            <option value="rule">{t("byRule")}</option><option value="doctor">{t("byDoctor")}</option>
          </select>
        </div>
      </div>
      {error ? <ErrorState message={error} onRetry={() => void load()} />
        : report === null ? <Skeleton rows={4} label={t("loading")} />
        : report.rows.length === 0 ? <EmptyState title={t("none")} />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">{t(groupBy === "rule" ? "col.rule" : "col.doctor")}</th><th scope="col">{t("col.due")}</th><th scope="col">{t("col.messaged")}</th><th scope="col">{t("col.booked")}</th><th scope="col">{t("col.conversion")}</th><th scope="col">{t("col.revenue")}</th></tr></thead>
              <tbody>
                {report.rows.map((r) => (
                  <tr key={r.key}>
                    <td>{r.label || (groupBy === "rule" ? t("consult") : t("noDoctor"))}</td>
                    <td>{r.due}</td><td>{r.messaged}</td><td>{r.booked}</td><td>{r.conversionPct}%</td><td>{money(r.revenueMinor)}</td>
                  </tr>
                ))}
                {total && <tr><td><strong>{t("total")}</strong></td><td>{total.due}</td><td>{total.messaged}</td><td>{total.booked}</td><td>{total.conversionPct}%</td><td>{money(total.revenueMinor)}</td></tr>}
              </tbody>
            </table>
          </div>
        )}
    </div>
  );
}
