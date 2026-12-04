"use client";

import Link from "next/link";
import { useCallback, useEffect, useState } from "react";
import { formatNumber } from "@nabd/i18n";
import Dialog from "../../../components/ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import { api, errorText } from "../../../lib/api";
import { clinicToday } from "../../../lib/clinicTime";
import { can } from "../../../lib/permissions";
import { usePharmacyCapabilities } from "../../../lib/pharmacyCapabilities";
import { expiryInput, expiryLabel, expiryTone, stockQuery, type StockBatchRow, type StockItem } from "../../../lib/pharmacyStock";
import s from "./stock.module.css";

type Page = { items: StockItem[]; nextCursor: string | null };
const money = (n: number | null | undefined) => (n == null ? "—" : formatNumber(n, { min: 2, max: 2 }));

/** PHL-005: the stock list (on hand, nearest expiry, value) with a batch drawer. A Hybrid clinic has one implicit batch per item, so
 * batch and expiry columns and the drawer are absent there. Batch corrections (number, expiry, location, never quantity) need pharmacy:edit. */
export default function StockScreen() {
  const caps = usePharmacyCapabilities(true);
  const hybrid = caps?.mode === "hybrid";
  const [q, setQ] = useState("");
  const [within, setWithin] = useState("");
  const [items, setItems] = useState<StockItem[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [more, setMore] = useState(false);
  const [open, setOpen] = useState<StockItem | null>(null);
  const today = clinicToday();

  const load = useCallback(async (append: boolean, cursor: string | null) => {
    setError(null);
    if (append) setMore(true);
    try {
      const p = await api.get<Page>(`/pharmacy/stock?${stockQuery(q, within, cursor)}`);
      setItems((prev) => (append && prev ? [...prev, ...p.items] : p.items));
      setNext(p.nextCursor);
    } catch (e) { setError(errorText(e, "Couldn't load the stock.")); } finally { setMore(false); }
  }, [q, within]);
  useEffect(() => { const t = setTimeout(() => void load(false, null), 250); return () => clearTimeout(t); }, [load]);

  return (
    <>
      <div className={s.bar}>
        <input className={s.input} type="search" aria-label="Search items" placeholder="Search items" value={q} onChange={(e) => setQ(e.target.value)} />
        {!hybrid && <input className={s.input} inputMode="numeric" aria-label="Expiring within (days)" placeholder="Expiring within (days)" value={within} onChange={(e) => setWithin(e.target.value)} />}
        {can("pharmacy:edit") && <Link href="/pharmacy/stock-take" className={s.btn}>Stock take</Link>}
      </div>
      {!items && !error && <Skeleton rows={5} label="Loading stock" />}
      {error && <ErrorState message={error} onRetry={() => void load(false, null)} />}
      {items && items.length === 0 && !error && <EmptyState icon="package" title="No stocked items found" hint="Change the search, or receive stock from Purchase." />}
      {items && items.length > 0 && (
        <>
          <table className={s.table}>
            <thead><tr>
              <th scope="col">Item</th><th scope="col" className={s.num}>On hand</th>
              {!hybrid && <><th scope="col">Nearest expiry</th><th scope="col" className={s.num}>Batches</th></>}
              <th scope="col" className={s.num}>Value</th>
            </tr></thead>
            <tbody>
              {items.map((i) => (
                <tr key={i.itemId}>
                  <td>{hybrid ? i.name : <button type="button" className={s.btn} onClick={() => setOpen(i)} aria-label={`Batches of ${i.name}`}>{i.name}</button>}</td>
                  <td className={s.num}>{i.onHand}</td>
                  {!hybrid && <>
                    <td className={s[`tone_${expiryTone(i.nearestExpiry, today)}`]}>{expiryLabel(i.nearestExpiry)}</td>
                    <td className={s.num}>{i.batchCount}</td>
                  </>}
                  <td className={s.num}>{money(i.value)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {next && <p><button type="button" className={s.btn} disabled={more} onClick={() => void load(true, next)}>{more ? "Loading…" : "Load more"}</button></p>}
        </>
      )}
      {open && !hybrid && <BatchDrawer item={open} today={today} onClose={() => setOpen(null)} />}
    </>
  );
}

function BatchDrawer({ item, today, onClose }: { item: StockItem; today: string; onClose: () => void }) {
  const [batches, setBatches] = useState<StockBatchRow[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [editing, setEditing] = useState<StockBatchRow | null>(null);
  const load = useCallback(async () => {
    setError(null);
    try { setBatches(await api.get<StockBatchRow[]>(`/pharmacy/items/${item.itemId}/batches`)); }
    catch (e) { setError(errorText(e, "Couldn't load the batches.")); }
  }, [item.itemId]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  return (
    <Dialog title={item.name} onClose={onClose} size="drawer">
      {!batches && !error && <Skeleton rows={3} label="Loading batches" />}
      {error && <ErrorState message={error} onRetry={() => void load()} />}
      {batches && batches.length === 0 && <EmptyState icon="package" title="No stock in any batch" />}
      {batches && batches.length > 0 && (
        <table className={s.table}>
          <thead><tr>
            <th scope="col">Batch</th><th scope="col">Expiry</th><th scope="col" className={s.num}>MRP</th><th scope="col" className={s.num}>Cost</th><th scope="col" className={s.num}>Qty</th><th scope="col">Location</th>
            {can("pharmacy:edit") && <th scope="col"><span className="sr-only">Correct</span></th>}
          </tr></thead>
          <tbody>
            {batches.map((b) => (
              <tr key={b.batchId}>
                <td>{b.batchNo ?? "OPENING"}{b.status !== "active" && <span className={s.msg}> ({b.status})</span>}</td>
                <td className={s[`tone_${expiryTone(b.expiryDate, today)}`]}>{expiryLabel(b.expiryDate)}</td>
                <td className={s.num}>{money(b.mrp)}</td><td className={s.num}>{money(b.purchaseRate)}</td><td className={s.num}>{b.qtyOnHand}</td>
                <td>{b.location ?? "—"}</td>
                {can("pharmacy:edit") && <td><button type="button" className={s.btn} onClick={() => setEditing(b)}>Correct</button></td>}
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {batches?.some((b) => b.expiryUnknown) && <p className={s.msg} role="status">Some stock has no expiry date. Count it by batch at the next stock take to record the expiry.</p>}
      {editing && <CorrectBatch batch={editing} onClose={() => setEditing(null)} onSaved={() => { setEditing(null); void load(); }} />}
    </Dialog>
  );
}

/** PATCH /pharmacy/batches/{id}: batch number, expiry and location with a reason; never the quantity. */
function CorrectBatch({ batch, onClose, onSaved }: { batch: StockBatchRow; onClose: () => void; onSaved: () => void }) {
  const [batchNo, setBatchNo] = useState(batch.batchNo ?? "");
  const [expiry, setExpiry] = useState(batch.expiryDate ?? "");
  const [location, setLocation] = useState(batch.location ?? "");
  const [reason, setReason] = useState("");
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    if (expiry.trim() && !expiryInput(expiry)) { setProblem("Expiry is a date (2027-06-30) or a month (2027-06)."); return; }
    if (reason.trim().length < 3) { setProblem("Give a reason."); return; }
    setBusy(true); setProblem(null);
    try {
      await api.patch(`/pharmacy/batches/${batch.batchId}`, {
        ...(batchNo.trim() !== (batch.batchNo ?? "") ? { batchNo: batchNo.trim() } : {}),
        ...(expiry.trim() !== (batch.expiryDate ?? "") ? { expiryDate: expiry.trim() } : {}),
        ...(location.trim() !== (batch.location ?? "") ? { location: location.trim() } : {}),
        reason: reason.trim(),
      });
      onSaved();
    } catch (err) { setProblem(errorText(err, "Couldn't save the correction.")); } finally { setBusy(false); }
  };
  return (
    <Dialog title="Correct batch" onClose={onClose}>
      <form className={s.form} onSubmit={submit}>
        <label>Batch number<input className={s.input} value={batchNo} onChange={(e) => setBatchNo(e.target.value)} maxLength={80} /></label>
        <label>Expiry (YYYY-MM or YYYY-MM-DD)<input className={s.input} value={expiry} onChange={(e) => setExpiry(e.target.value)} maxLength={10} /></label>
        <label>Location<input className={s.input} value={location} onChange={(e) => setLocation(e.target.value)} maxLength={80} /></label>
        <label>Reason<input className={s.input} value={reason} onChange={(e) => setReason(e.target.value)} maxLength={200} /></label>
        {problem && <p className={`${s.msg} ${s.err}`} role="alert">{problem}</p>}
        <div className={s.bar}>
          <button type="submit" className={`${s.btn} ${s.btnPrimary}`} disabled={busy}>{busy ? "Saving…" : "Save correction"}</button>
          <button type="button" className={s.btn} onClick={onClose}>Cancel</button>
        </div>
      </form>
    </Dialog>
  );
}
