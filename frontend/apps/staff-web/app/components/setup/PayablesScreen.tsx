"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import styles from "../../(clinic)/setup/setup.module.css";
import sa from "./stockAlerts.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText, reasonText, intentKeys } from "../../lib/api";
import { formatNumber } from "@nabd/i18n";
import { PAY_METHODS, allocateOldestFirst, allocationBody, matchLabel, paymentProblem, toMinor } from "../../lib/payables";

type Money = number | string;
type Payable = { supplierId: string; supplierName: string; due: Money; billCount: number; mismatchCount: number;
  buckets: { days0to30: Money; days31to60: Money; days61to90: Money; days90plus: Money } };
type Bill = { receiptId: string; billNumber: string; billDate: string; dueDate?: string | null; subtotal: Money; billTotal?: Money | null; amount: Money;
  matchStatus: string; variancePct?: Money | null; allocated: Money; outstanding: Money };

const FIX2 = { min: 2, max: 2 };
const money = (v: Money | null | undefined) => (v == null ? "" : formatNumber(Number(v), FIX2));
const thisMonth = () => new Date().toISOString().slice(0, 7);

/** PHL-028: what is owed to each supplier, with ageing; per supplier the bills (invoice total matched to the receipt) and a payment form.
 * Rendered only for pharmacy:payables holders (page AccessGate). */
export default function PayablesScreen() {
  const [rows, setRows] = useState<Payable[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState<Payable | null>(null);
  const [month, setMonth] = useState(thisMonth());
  const [exportNote, setExportNote] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try { setRows(await api.get<Payable[]>("/pharmacy/payables")); } catch (e) { setError(errorText(e, "Couldn't load what is owed to suppliers.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const exportCsv = async () => {
    setExportNote(null);
    try {
      const csv = await api.get<string>(`/pharmacy/payables/export?month=${encodeURIComponent(month)}`, { as: "text" });
      const url = URL.createObjectURL(new Blob([csv], { type: "text/csv;charset=utf-8" }));
      const a = document.createElement("a");
      a.href = url; a.download = `supplier-payables-${month}.csv`; a.click();
      URL.revokeObjectURL(url);
    } catch (e) { setExportNote(reasonText(e, "Couldn't export the month.")); }
  };

  return (
    <section aria-labelledby="pay-title">
      <h2 id="pay-title" className={styles.cardTitle}>Owed to suppliers</h2>
      <div className={sa.bar}>
        <label className={styles.label} htmlFor="pay-month">Month</label>
        <input id="pay-month" type="month" className={`${styles.input} ${sa.target}`} style={{ inlineSize: "auto" }} value={month} onChange={(e) => setMonth(e.target.value)} />
        <button type="button" className={`${styles.btn} ${sa.target}`} disabled={!month} onClick={() => void exportCsv()}>Export CSV</button>
        {exportNote && <span role="alert">{exportNote}</span>}
      </div>
      {error ? <ErrorState message={error} onRetry={load} /> : !rows ? <Skeleton rows={4} label="Loading what is owed" />
        : rows.length === 0 ? <EmptyState icon="inbox" title="Nothing is owed to any supplier." hint="Bills appear here once a delivery is received against a supplier." />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">Supplier</th><th scope="col" className={sa.num}>Due</th><th scope="col" className={sa.num}>0-30 d</th><th scope="col" className={sa.num}>31-60 d</th>
                <th scope="col" className={sa.num}>61-90 d</th><th scope="col" className={sa.num}>Over 90 d</th><th scope="col">Bills</th><th scope="col">Details</th></tr></thead>
              <tbody>
                {rows.map((r) => (
                  <tr key={r.supplierId}>
                    <th scope="row">{r.supplierName}</th>
                    <td className={sa.num}>{money(r.due)}</td><td className={sa.num}>{money(r.buckets.days0to30)}</td><td className={sa.num}>{money(r.buckets.days31to60)}</td>
                    <td className={sa.num}>{money(r.buckets.days61to90)}</td><td className={sa.num}>{money(r.buckets.days90plus)}</td>
                    <td>{r.billCount}{r.mismatchCount > 0 && <span className={`${styles.pill} ${styles.pillExpired}`}> {r.mismatchCount} mismatch</span>}</td>
                    <td><button type="button" className={`${styles.btn} ${sa.target}`} aria-label={`Open ${r.supplierName}`} onClick={() => setOpen(r)}>Open</button></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      {open && <SupplierPanel supplier={open} onClose={() => setOpen(null)} onChanged={load} />}
    </section>
  );
}

function SupplierPanel({ supplier, onClose, onChanged }: { supplier: Payable; onClose: () => void; onChanged: () => Promise<void> }) {
  const [bills, setBills] = useState<Bill[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [totals, setTotals] = useState<Record<string, string>>({});
  const [amount, setAmount] = useState("");
  const [method, setMethod] = useState<string>("bank");
  const [reference, setReference] = useState("");
  const [alloc, setAlloc] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const [done, setDone] = useState<string | null>(null);
  const keys = useRef(intentKeys()); // a retried payment replays instead of recording twice

  const load = useCallback(async () => {
    setError(null);
    try { setBills(await api.get<Bill[]>(`/pharmacy/payables/${supplier.supplierId}/bills`)); } catch (e) { setError(errorText(e, "Couldn't load this supplier's bills.")); }
  }, [supplier.supplierId]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const openBills = (bills ?? []).filter((b) => Number(b.outstanding) > 0).reverse(); // oldest first

  const saveInvoice = async (b: Bill) => {
    const v = totals[b.receiptId] ?? "";
    const n = Number(v);
    if (v.trim() === "" || !Number.isFinite(n) || n < 0 || !/^\d+(\.\d{1,2})?$/.test(v.trim())) { setProblem("Enter the supplier's invoice total, with at most two decimals."); return; }
    setBusy(true); setProblem(null); setDone(null);
    try {
      await api.put(`/pharmacy/receipts/${b.receiptId}/supplier-bill`, { billTotal: n });
      setTotals((t) => ({ ...t, [b.receiptId]: "" }));
      await Promise.all([load(), onChanged()]);
    } catch (e) { setProblem(reasonText(e, "Couldn't save the invoice total.")); } finally { setBusy(false); }
  };

  const pay = async (e: React.FormEvent) => {
    e.preventDefault();
    const p = paymentProblem(amount, alloc, openBills);
    if (p) { setProblem(p); return; }
    const body = { supplierId: supplier.supplierId, amount: Number(amount), method, reference: reference.trim() || undefined, allocations: allocationBody(alloc) };
    setBusy(true); setProblem(null); setDone(null);
    try {
      await api.post("/pharmacy/supplier-payments", body, { idempotencyKey: keys.current.get("pay", body) });
      keys.current.done("pay");
      setAmount(""); setReference(""); setAlloc({}); setDone("Payment recorded.");
      await Promise.all([load(), onChanged()]);
    } catch (err) { setProblem(reasonText(err, "Couldn't record the payment.")); } finally { setBusy(false); }
  };

  return (
    <section className={styles.card} aria-label={`${supplier.supplierName} bills`}>
      <div className={sa.bar}>
        <h3 className={styles.cardTitle}>{supplier.supplierName}</h3>
        <button type="button" className={`${styles.btn} ${sa.target}`} onClick={onClose}>Close</button>
      </div>
      {error ? <ErrorState message={error} onRetry={load} /> : !bills ? <Skeleton rows={3} label="Loading the bills" />
        : bills.length === 0 ? <EmptyState icon="inbox" title="No bills for this supplier." />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">Bill</th><th scope="col">Date</th><th scope="col">Due</th><th scope="col" className={sa.num}>Receipt</th><th scope="col" className={sa.num}>Invoice</th>
                <th scope="col">Match</th><th scope="col" className={sa.num}>Left to pay</th><th scope="col">Supplier invoice total</th></tr></thead>
              <tbody>
                {bills.map((b) => (
                  <tr key={b.receiptId}>
                    <th scope="row">{b.billNumber}</th><td>{b.billDate}</td><td>{b.dueDate ?? ""}</td>
                    <td className={sa.num}>{money(b.subtotal)}</td><td className={sa.num}>{money(b.billTotal)}</td>
                    <td><span className={`${styles.pill} ${b.matchStatus === "matched" ? styles.pillDone : b.matchStatus === "mismatch" ? styles.pillExpired : styles.pillPending}`}>{matchLabel(b.matchStatus, b.variancePct)}</span></td>
                    <td className={sa.num}>{money(b.outstanding)}</td>
                    <td>
                      <input aria-label={`Invoice total for bill ${b.billNumber}`} inputMode="decimal" className={`${styles.input} ${sa.target}`} style={{ inlineSize: 120 }}
                        value={totals[b.receiptId] ?? ""} onChange={(e) => setTotals({ ...totals, [b.receiptId]: e.target.value })} />{" "}
                      <button type="button" className={`${styles.btn} ${sa.target}`} disabled={busy || !(totals[b.receiptId] ?? "").trim()} onClick={() => void saveInvoice(b)}>Save</button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      <form onSubmit={pay} aria-label="Record a payment">
        <h4 className={styles.cardTitle}>Record a payment</h4>
        <div className={sa.bar}>
          <label className={styles.label} htmlFor="pay-amt">Amount</label>
          <input id="pay-amt" inputMode="decimal" className={`${styles.input} ${sa.target}`} style={{ inlineSize: 140 }} value={amount} onChange={(e) => setAmount(e.target.value)} />
          <label className={styles.label} htmlFor="pay-method">Method</label>
          <select id="pay-method" className={`${styles.select} ${sa.target}`} style={{ inlineSize: "auto" }} value={method} onChange={(e) => setMethod(e.target.value)}>
            {PAY_METHODS.map((m) => <option key={m.id} value={m.id}>{m.label}</option>)}
          </select>
          <label className={styles.label} htmlFor="pay-ref">Reference</label>
          <input id="pay-ref" maxLength={100} className={`${styles.input} ${sa.target}`} style={{ inlineSize: 180 }} value={reference} onChange={(e) => setReference(e.target.value)} />
        </div>
        {openBills.length > 0 && (
          <fieldset className={styles.plainFieldset}>
            <legend className={styles.label}>Apply to bills (anything left over is paid on account)</legend>
            {openBills.map((b) => (
              <div key={b.receiptId} className={sa.bar}>
                <label htmlFor={`pay-al-${b.receiptId}`}>{b.billNumber} (left {money(b.outstanding)})</label>
                <input id={`pay-al-${b.receiptId}`} inputMode="decimal" className={`${styles.input} ${sa.target}`} style={{ inlineSize: 120 }}
                  value={alloc[b.receiptId] ?? ""} onChange={(e) => setAlloc({ ...alloc, [b.receiptId]: e.target.value })} />
              </div>
            ))}
            <button type="button" className={`${styles.btn} ${sa.target}`} disabled={toMinor(amount) === null} onClick={() => setAlloc(allocateOldestFirst(amount, openBills))}>Fill oldest first</button>
          </fieldset>
        )}
        <div className={sa.bar}>
          <button type="submit" className={`${styles.btnPrimary} ${sa.target}`} disabled={busy}>{busy ? "Saving…" : "Record payment"}</button>
          {problem && <span role="alert">{problem}</span>}
          {done && <span role="status">{done}</span>}
        </div>
      </form>
    </section>
  );
}
