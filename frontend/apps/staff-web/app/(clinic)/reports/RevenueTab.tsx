"use client";

import { moneyFormatter } from "@nabd/i18n";
import { useEffect, useState } from "react";
import { api } from "../../lib/api";
import styles from "./reports.module.css";

// GET /v1/reports/revenue (ReportsController.revenue, ADM-048). Amounts are minor units.
type Row = { key: string; label: string; amountMinor: number; count: number };
type Revenue = { currency: string; totalMinor: number; rows: Row[]; payerMix: Row[]; insurerMixAvailable: boolean };
type GroupBy = "service" | "doctor" | "payer";
const GROUPS: [GroupBy, string][] = [["service", "By service"], ["doctor", "By doctor"], ["payer", "By payer"]];
const PAYER_LABEL: Record<string, string> = { self_pay: "Self-pay", package: "Package", insurer: "Insurer" };

export default function RevenueTab({ from, to }: { from: string; to: string }) {
  const [groupBy, setGroupBy] = useState<GroupBy>("service");
  const [data, setData] = useState<Revenue | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let live = true;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- reset before refetch when the filter changes
    setFailed(false);
    api.get<Revenue>(`/reports/revenue?from=${from}&to=${to}&groupBy=${groupBy}`).then(
      (d) => live && setData(d), () => live && setFailed(true));
    return () => { live = false; };
  }, [from, to, groupBy]);

  // shortcut: assumes 2 minor digits (INR, SAR, AED); add a currency exponent when a 3-digit currency ships.
  const cur = data ? moneyFormatter(data.currency) : null;
  const fmt = (minor: number) => (cur ? cur.format(minor / 100) : "");
  const label = (r: Row) => (groupBy === "payer" ? PAYER_LABEL[r.key] ?? r.label : r.label);

  return (
    <>
      <div className={styles.segmented} role="group" aria-label="Group revenue">
        {GROUPS.map(([key, text]) => (
          <button key={key} type="button" aria-pressed={groupBy === key} className={groupBy === key ? styles.segOn : styles.seg}
            onClick={() => setGroupBy(key)}>{text}</button>
        ))}
      </div>
      {failed ? (
        <div className={styles.errorState} role="alert">Couldn&apos;t load revenue. Try again.</div>
      ) : !data ? (
        <div className={styles.muted} role="status">Loading revenue…</div>
      ) : (
        <>
          <div className={styles.card + " " + styles.section}>
            <div className={styles.sectionHeader}><h3 className={styles.sectionTitle}>Revenue {fmt(data.totalMinor)}</h3></div>
            {data.rows.length === 0 ? (
              <div className={styles.muted}>No invoices in this period.</div>
            ) : (
              <div style={{ overflowX: "auto" }}><table className={styles.table}>
                <thead><tr><th scope="col">{GROUPS.find(([k]) => k === groupBy)?.[1].replace("By ", "")}</th><th scope="col">Invoices</th><th scope="col">Amount ({data.currency})</th></tr></thead>
                <tbody>
                  {data.rows.map((r) => (
                    <tr key={r.key}><td>{label(r)}</td><td>{r.count || "—"}</td><td>{fmt(r.amountMinor)}</td></tr>
                  ))}
                </tbody>
              </table></div>
            )}
          </div>
          <div className={styles.card + " " + styles.section}>
            <div className={styles.sectionHeader}><h3 className={styles.sectionTitle}>Payer mix</h3></div>
            {data.payerMix.map((r) => (
              <div key={r.key} className={styles.columnValue}>
                {PAYER_LABEL[r.key] ?? r.label}: {data.totalMinor ? Math.round((r.amountMinor * 100) / data.totalMinor) : 0}% ({fmt(r.amountMinor)})
              </div>
            ))}
            {!data.insurerMixAvailable && <div className={styles.muted}>Insurer mix appears once claims are enabled.</div>}
          </div>
        </>
      )}
    </>
  );
}
