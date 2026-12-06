"use client";

import { useCallback, useEffect, useState } from "react";
import styles from "../../(clinic)/setup/setup.module.css";
import sa from "./stockAlerts.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import { formatNumber } from "@nabd/i18n";
import { REPORT_TABS, ratePct, toCsv, type ReportTab } from "../../lib/pharmacyReports";

type Money = number | string;
type ValRow = { key: string; label: string; batchNo?: string | null; expiryDate?: string | null; qtyOnHand: number; valueAtCost: Money; valueAtMrp: Money };
type Val = { asOf: string; rows: ValRow[]; qtyOnHand: number; valueAtCost: Money; valueAtMrp: Money };
type SalesRow = { key: string; label: string; qtySold: number; returns: number; netSales: Money; cogs: Money; margin: Money; writeOffs: Money };
type Sales = { from: string; to: string; rows: SalesRow[]; totals: SalesRow };
type AttachRow = { doctorId?: string | null; doctorName?: string | null; signed: number; dispensed: number; rate?: number | null };
type Attach = { from: string; to: string; rows: AttachRow[]; totals: AttachRow };
type Move = { id: string; occurredAt?: string; kind: string; delta: number; qtyAfter: number; reason?: string | null; batchNo?: string | null; actorName?: string | null };
type MovePage = { items: Move[]; nextCursor?: string | null };
type StockItem = { itemId: string; name: string };

const FIX2 = { min: 2, max: 2 };
const money = (v: Money | null | undefined) => (v == null ? "" : formatNumber(Number(v), FIX2));

function download(name: string, csv: string) {
  const url = URL.createObjectURL(new Blob([csv], { type: "text/csv;charset=utf-8" }));
  const a = document.createElement("a");
  a.href = url; a.download = name; a.click();
  URL.revokeObjectURL(url);
}

/** PHL-030: the owner's pharmacy valuation, sales and margin, attach rate and movement history. Rendered only for pharmacy:report holders (page AccessGate). */
export default function PharmacyReports() {
  const [tab, setTab] = useState<ReportTab>("valuation");
  return (
    <section aria-labelledby="pr-title">
      <h2 id="pr-title" className={styles.cardTitle}>Pharmacy reports</h2>
      <div className={sa.tabs} role="tablist" aria-label="Report">
        {REPORT_TABS.map((t) => (
          <button key={t.id} type="button" role="tab" aria-selected={tab === t.id} className={tab === t.id ? sa.tabOn : sa.tab} onClick={() => setTab(t.id)}>{t.label}</button>
        ))}
      </div>
      {tab === "valuation" && <ValuationTab />}
      {tab === "sales" && <SalesTab />}
      {tab === "attach" && <AttachTab />}
      {tab === "movements" && <MovementsTab />}
    </section>
  );
}

/** Loads one report; a failed load shows the error with retry, an empty one the empty state. */
function useReport<T>(path: string, fallback: string) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(async () => {
    setError(null); setData(null);
    try { setData(await api.get<T>(path)); } catch (e) { setError(errorText(e, fallback)); }
  }, [path, fallback]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);
  return { data, error, load };
}

function ValuationTab() {
  const [by, setBy] = useState("item");
  const { data, error, load } = useReport<Val>(`/reports/pharmacy/valuation?groupBy=${by}`, "Couldn't load the stock valuation.");
  return (
    <>
      <div className={sa.bar}>
        <label className={styles.label} htmlFor="pr-vby">Group by</label>
        <select id="pr-vby" className={`${styles.select} ${sa.target}`} value={by} onChange={(e) => setBy(e.target.value)}>
          <option value="item">Item</option><option value="batch">Batch</option><option value="class">Schedule class</option>
        </select>
        <button type="button" className={`${styles.btn} ${sa.target}`} disabled={!data || data.rows.length === 0}
          onClick={() => data && download("stock-valuation.csv", toCsv(["Name", "Batch", "Expiry", "Qty", "Value at cost", "Value at MRP"], data.rows.map((r) => [r.label, r.batchNo, r.expiryDate, r.qtyOnHand, r.valueAtCost, r.valueAtMrp])))}>Export CSV</button>
      </div>
      {error ? <ErrorState message={error} onRetry={load} /> : !data ? <Skeleton rows={4} label="Loading the stock valuation" />
        : data.rows.length === 0 ? <EmptyState icon="package" title="No stock on the shelf." />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">Name</th>{by === "batch" && <><th scope="col">Batch</th><th scope="col">Expiry</th></>}<th scope="col">Qty</th><th scope="col">At cost</th><th scope="col">At MRP</th></tr></thead>
              <tbody>
                {data.rows.map((r) => (
                  <tr key={r.key}><td>{r.label}</td>{by === "batch" && <><td>{r.batchNo}</td><td>{r.expiryDate}</td></>}
                    <td className={sa.num}>{formatNumber(r.qtyOnHand)}</td><td className={sa.num}>{money(r.valueAtCost)}</td><td className={sa.num}>{money(r.valueAtMrp)}</td></tr>
                ))}
                <tr><th scope="row">Total as of {data.asOf}</th>{by === "batch" && <><td /><td /></>}<td className={sa.num}>{formatNumber(data.qtyOnHand)}</td><td className={sa.num}>{money(data.valueAtCost)}</td><td className={sa.num}>{money(data.valueAtMrp)}</td></tr>
              </tbody>
            </table>
          </div>
        )}
    </>
  );
}

function SalesTab() {
  const [by, setBy] = useState("item");
  const { data, error, load } = useReport<Sales>(`/reports/pharmacy/sales?groupBy=${by}`, "Couldn't load sales and margin.");
  return (
    <>
      <div className={sa.bar}>
        <label className={styles.label} htmlFor="pr-sby">Group by</label>
        <select id="pr-sby" className={`${styles.select} ${sa.target}`} value={by} onChange={(e) => setBy(e.target.value)}>
          <option value="item">Item</option><option value="supplier">Supplier</option><option value="day">Day</option>
        </select>
        <button type="button" className={`${styles.btn} ${sa.target}`} disabled={!data || data.rows.length === 0}
          onClick={() => data && download("sales-margin.csv", toCsv(["Name", "Sold", "Returned", "Net sales", "Cost of goods", "Margin", "Write-offs"], data.rows.map((r) => [r.label, r.qtySold, r.returns, r.netSales, r.cogs, r.margin, r.writeOffs])))}>Export CSV</button>
      </div>
      {error ? <ErrorState message={error} onRetry={load} /> : !data ? <Skeleton rows={4} label="Loading sales and margin" />
        : data.rows.length === 0 ? <EmptyState icon="package" title="No pharmacy sales in the last 30 days." />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">Name</th><th scope="col">Sold</th><th scope="col">Returned</th><th scope="col">Net sales</th><th scope="col">Cost</th><th scope="col">Margin</th><th scope="col">Write-offs</th></tr></thead>
              <tbody>
                {[...data.rows, { ...data.totals, key: "_t", label: `Total ${data.from} to ${data.to}` }].map((r) => (
                  <tr key={r.key}><td>{r.label}</td><td className={sa.num}>{formatNumber(r.qtySold)}</td><td className={sa.num}>{formatNumber(r.returns)}</td>
                    <td className={sa.num}>{money(r.netSales)}</td><td className={sa.num}>{money(r.cogs)}</td><td className={sa.num}>{money(r.margin)}</td><td className={sa.num}>{money(r.writeOffs)}</td></tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
    </>
  );
}

function AttachTab() {
  const { data, error, load } = useReport<Attach>("/reports/pharmacy/attach-rate", "Couldn't load the attach rate.");
  return (
    <>
      <p className={styles.subtitle}>Signed prescriptions with in-house items that were dispensed, per doctor, over the last 30 days.</p>
      {error ? <ErrorState message={error} onRetry={load} /> : !data ? <Skeleton rows={3} label="Loading the attach rate" />
        : data.rows.length === 0 ? <EmptyState icon="package" title="No signed prescriptions in the last 30 days." />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">Doctor</th><th scope="col">Signed</th><th scope="col">Dispensed</th><th scope="col">Attach rate</th></tr></thead>
              <tbody>
                {[...data.rows, { ...data.totals, doctorId: "_t", doctorName: "All doctors" }].map((r) => (
                  <tr key={r.doctorId ?? r.doctorName}><td>{r.doctorName}</td><td className={sa.num}>{formatNumber(r.signed)}</td><td className={sa.num}>{formatNumber(r.dispensed)}</td><td className={sa.num}>{ratePct(r.rate)}</td></tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
    </>
  );
}

function MovementsTab() {
  const [q, setQ] = useState("");
  const [found, setFound] = useState<StockItem[] | null>(null);
  const [item, setItem] = useState<StockItem | null>(null);
  const [page, setPage] = useState<MovePage | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const search = async () => {
    if (!q.trim()) return;
    setError(null);
    try { setFound((await api.get<{ items: StockItem[] }>(`/pharmacy/stock?limit=20&q=${encodeURIComponent(q.trim())}`)).items); } catch (e) { setError(errorText(e, "Couldn't search the items.")); }
  };
  const open = async (it: StockItem, cursor?: string) => {
    setError(null); setBusy(true);
    if (!cursor) { setItem(it); setPage(null); }
    try {
      const next = await api.get<MovePage>(`/pharmacy/items/${it.itemId}/stock-movements?limit=50${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`);
      setPage((p) => (cursor && p ? { items: [...p.items, ...next.items], nextCursor: next.nextCursor } : next));
    } catch (e) { setError(errorText(e, "Couldn't load the movement history.")); } finally { setBusy(false); }
  };

  return (
    <>
      <div className={sa.bar}>
        <label className={styles.label} htmlFor="pr-mq">Item</label>
        <input id="pr-mq" className={`${styles.input} ${sa.target}`} value={q} onChange={(e) => setQ(e.target.value)} onKeyDown={(e) => { if (e.key === "Enter") void search(); }} />
        <button type="button" className={`${styles.btn} ${sa.target}`} onClick={search}>Find</button>
      </div>
      {found && found.length === 0 && <EmptyState icon="package" title="No item matches that name." />}
      {found && found.length > 0 && (
        <ul>{found.map((f) => <li key={f.itemId}><button type="button" className={`${styles.btn} ${sa.target}`} onClick={() => void open(f)}>{f.name}</button></li>)}</ul>
      )}
      {error && <ErrorState message={error} onRetry={item ? () => open(item) : search} />}
      {item && !error && (!page ? <Skeleton rows={4} label="Loading the movement history" />
        : page.items.length === 0 ? <EmptyState icon="package" title={`No stock movements for ${item.name}.`} />
        : (
          <>
            <div className={styles.tableWrap}>
              <table className={styles.table}>
                <thead><tr><th scope="col">When</th><th scope="col">Kind</th><th scope="col">Change</th><th scope="col">On hand after</th><th scope="col">Batch</th><th scope="col">By</th></tr></thead>
                <tbody>{page.items.map((m) => <tr key={m.id}><td>{m.occurredAt}</td><td>{m.kind}</td><td className={sa.num}>{formatNumber(m.delta)}</td><td className={sa.num}>{formatNumber(m.qtyAfter)}</td><td>{m.batchNo}</td><td>{m.actorName}</td></tr>)}</tbody>
              </table>
            </div>
            {page.nextCursor && <button type="button" className={`${styles.btn} ${sa.target}`} disabled={busy} onClick={() => void open(item, page.nextCursor!)}>Load more</button>}
          </>
        ))}
    </>
  );
}
