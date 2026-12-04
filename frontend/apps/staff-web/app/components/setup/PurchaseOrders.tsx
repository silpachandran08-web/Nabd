"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import ph from "./pharmacy.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText, intentKeys, reasonText } from "../../lib/api";
import { usePermissions } from "../../lib/usePermissions";
import { getIdentity, getStaffId } from "../../lib/session";
import { formatClinicDate } from "../../lib/clinicTime";
import { useClinicTimeZone } from "../../lib/useClinicTimeZone";
import { formatMoney } from "@nabd/i18n/format";
import {
  EMPTY_ROW, PO_STATUS_FILTERS, awaitsApproval, canApprove, canCancel, canSend, draftBody, draftProblem, parseThreshold, poCurrency,
  poStatusLabel, qtyProblem, rateProblem, receivedText, sendFailure, sendOutcome, totalMinor, type DraftRow,
} from "../../lib/purchaseOrders";
import { canReceive, isReceived, rateWarning, receiveBody, receiveFailure, receiveOutcome, receiveProblem, receiveRows, variancePct, type ReceiveRow } from "../../lib/poReceipt";
import { clinicToday } from "../../lib/clinicTime";
import type { PharmacyPurchaseOrder, PharmacyPurchaseOrderList, PharmacyPurchaseOrderSummary, PharmacyPurchaseOrders, PharmacyPurchaseSettings, PharmacySupplier } from "@nabd/api-client/generated";

type Item = { id: string; name: string; code: string; active: boolean; price?: number };

/** PHL-026: purchase orders: list with a status filter, a draft form (supplier and item pickers), and the PO's approve / send / cancel / received view. */
export default function PurchaseOrders({ suppliers, openId, onOpened }: { suppliers: PharmacySupplier[]; openId?: string | null; onOpened?: () => void }) {
  const { can } = usePermissions();
  const tz = useClinicTimeZone();
  const currency = poCurrency(getIdentity()?.tenantRegion);
  const money = (major: number | undefined) => formatMoney(major ?? 0, currency);
  const [status, setStatus] = useState("");
  const [rows, setRows] = useState<PharmacyPurchaseOrderSummary[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try { setRows((await api.get<PharmacyPurchaseOrderList>(`/pharmacy/purchase-orders${status ? `?status=${status}` : ""}`)).orders ?? []); }
    catch (e) { setError(errorText(e, "Couldn't load the purchase orders.")); }
  }, [status]);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);
  useEffect(() => { if (openId) { void Promise.resolve().then(() => { setSelected(openId); onOpened?.(); }); } }, [openId, onOpened]);

  return (
    <>
      <ThresholdCard money={money} canSet={can("pharmacy:approve")} />
      <div className={ph.formRow} style={{ alignItems: "end", marginBottom: 16 }}>
        <label>Status
          <select aria-label="Filter by status" value={status} style={{ minHeight: 44, width: "100%" }} onChange={(e) => setStatus(e.target.value)}>
            {PO_STATUS_FILTERS.map((f) => <option key={f.id} value={f.id}>{f.label}</option>)}
          </select>
        </label>
        <button type="button" style={{ flex: "0 0 auto", minHeight: 44 }} onClick={() => setCreating((v) => !v)}>{creating ? "Close the form" : "New purchase order"}</button>
      </div>
      {creating && <DraftForm suppliers={suppliers} money={money} onCreated={(o) => { setCreating(false); setSelected(o[0]?.id ?? null); void load(); }} />}
      {selected && <OrderView key={selected} id={selected} money={money} tz={tz} onClose={() => setSelected(null)} onChanged={() => void load()} />}
      {error ? <ErrorState message={error} onRetry={() => void load()} /> : rows === null ? <Skeleton rows={4} label="Loading the purchase orders" /> : rows.length === 0 ? (
        <EmptyState icon="inbox" title="No purchase orders" hint={status ? "None with this status." : "Create one here, or from the reorder suggestions."} />
      ) : (
        <div className={ph.rule}>
          <table className={ph.ruleTable}>
            <thead><tr><th scope="col">PO</th><th scope="col">Supplier</th><th scope="col">Status</th><th scope="col">Lines</th><th scope="col">Total</th><th scope="col">Created</th><th scope="col">Details</th></tr></thead>
            <tbody>
              {rows.map((o) => (
                <tr key={o.id}>
                  <td>{o.poNumber ?? "Draft"}</td><td>{o.supplierName}</td>
                  <td>{poStatusLabel(o.status)}{o.status === "draft" && o.requiresApproval ? " · needs approval" : ""}</td>
                  <td>{o.lineCount}</td><td>{money(o.totalAmount)}</td><td>{o.createdAt ? formatClinicDate(o.createdAt, undefined, tz) : "—"}</td>
                  <td><button type="button" style={{ minHeight: 44 }} aria-label={`Open ${o.poNumber ?? "draft"} for ${o.supplierName}`} onClick={() => setSelected(o.id ?? null)}>Open</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}

function ThresholdCard({ money, canSet }: { money: (n: number | undefined) => string; canSet: boolean }) {
  const [current, setCurrent] = useState<PharmacyPurchaseSettings | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [raw, setRaw] = useState("");
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const load = useCallback(async () => {
    setError(null);
    try { const s = await api.get<PharmacyPurchaseSettings>("/pharmacy/purchase-orders/settings"); setCurrent(s); setRaw(s.approvalThreshold == null ? "" : String(s.approvalThreshold)); }
    catch (e) { setError(errorText(e, "Couldn't load the approval threshold.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    const p = parseThreshold(raw);
    if (!p.ok) { setProblem("Enter an amount with up to 2 decimals, or leave it empty for no approval."); return; }
    setBusy(true); setProblem(null);
    try { setCurrent(await api.put<PharmacyPurchaseSettings>("/pharmacy/purchase-orders/settings", p.value === null ? {} : { approvalThreshold: p.value })); }
    catch (err) { setProblem(reasonText(err, "Couldn't save the threshold.")); }
    finally { setBusy(false); }
  };

  if (error) return <ErrorState message={error} onRetry={() => void load()} />;
  if (!current) return <Skeleton rows={1} label="Loading the approval threshold" />;
  return (
    <section className={ph.rule} aria-label="Approval threshold" style={{ marginBottom: 16, padding: "var(--nb-space-12) var(--nb-space-16)" }}>
      {canSet ? (
        <form className={ph.formRow} onSubmit={(e) => void save(e)} style={{ alignItems: "end" }}>
          <label>Purchase orders at or above this amount need a second person&apos;s approval
            <input inputMode="decimal" value={raw} placeholder="Empty: no approval needed" style={{ minHeight: 44, width: "100%" }} onChange={(e) => setRaw(e.target.value)} />
          </label>
          <button type="submit" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }}>Save threshold</button>
          {problem && <span role="alert" className={ph.dim}>{problem}</span>}
        </form>
      ) : (
        <div>{current.approvalThreshold == null ? "No approval is needed before a purchase order is sent." : `Purchase orders of ${money(current.approvalThreshold)} or more need a second person's approval before they are sent.`}</div>
      )}
    </section>
  );
}

function DraftForm({ suppliers, money, onCreated }: { suppliers: PharmacySupplier[]; money: (n: number | undefined) => string; onCreated: (o: NonNullable<PharmacyPurchaseOrders["orders"]>) => void }) {
  const [items, setItems] = useState<Item[] | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [supplierId, setSupplierId] = useState("");
  const [rows, setRows] = useState<DraftRow[]>([EMPTY_ROW]);
  const [note, setNote] = useState("");
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const keys = useRef(intentKeys());
  const lock = useRef(false);

  const loadItems = useCallback(async () => {
    setLoadError(null);
    try { setItems((await api.get<Item[]>("/pharmacy/items")).filter((i) => i.active)); } catch (e) { setLoadError(errorText(e, "Couldn't load the item list.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(() => loadItems()); }, [loadItems]);

  const set = (i: number, k: keyof DraftRow, v: string) => {
    setProblem(null);
    setRows((prev) => {
      const next = prev.map((r, n) => (n === i ? { ...r, [k]: v } : r));
      const last = next[next.length - 1];
      return last.itemId || last.qty || last.rate ? [...next, EMPTY_ROW] : next; // the form always ends with one blank line
    });
  };
  const rateOf = (r: DraftRow) => (r.rate.trim() !== "" ? r.rate : String(items?.find((i) => i.id === r.itemId)?.price ?? ""));
  const total = totalMinor(rows.map((r) => ({ qty: r.qty, rate: rateOf(r) })));

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (lock.current) return;
    const p = draftProblem(supplierId, rows);
    if (p) { setProblem(p); return; }
    lock.current = true; setBusy(true); setProblem(null);
    const body = draftBody(supplierId, rows, note);
    try {
      const r = await api.post<PharmacyPurchaseOrders>("/pharmacy/purchase-orders", body, { idempotencyKey: keys.current.get("po", body) });
      keys.current.done("po");
      onCreated(r.orders ?? []);
    } catch (err) { setProblem(reasonText(err, "Couldn't create the purchase order.")); }
    finally { lock.current = false; setBusy(false); }
  };

  if (loadError) return <ErrorState message={loadError} onRetry={() => void loadItems()} />;
  if (items === null) return <Skeleton rows={3} label="Loading the item list" />;
  const active = suppliers.filter((s) => s.active);
  if (active.length === 0) return <EmptyState icon="inbox" title="Add a supplier first" hint="Purchase orders are made out to a supplier. Add one on the Suppliers tab." />;
  return (
    <form className={ph.rule} onSubmit={(e) => void submit(e)} aria-label="New purchase order" style={{ marginBottom: 16, padding: "var(--nb-space-12) var(--nb-space-16)" }}>
      <div className={ph.formRow} style={{ marginBottom: 12 }}>
        <label>Supplier
          <select value={supplierId} style={{ minHeight: 44, width: "100%" }} onChange={(e) => { setSupplierId(e.target.value); setProblem(null); }}>
            <option value="" disabled>Pick a supplier…</option>
            {active.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
          </select>
        </label>
        <label>Note (optional)<input value={note} maxLength={500} style={{ minHeight: 44, width: "100%" }} onChange={(e) => setNote(e.target.value)} /></label>
      </div>
      <table className={ph.ruleTable}>
        <thead><tr><th scope="col">Item</th><th scope="col">Quantity</th><th scope="col">Rate</th></tr></thead>
        <tbody>
          {rows.map((r, i) => (
            <tr key={i}>
              <td>
                <select aria-label={`Item, line ${i + 1}`} value={r.itemId} style={{ minHeight: 44, width: "100%" }} onChange={(e) => set(i, "itemId", e.target.value)}>
                  <option value="">Pick an item…</option>
                  {items.map((it) => <option key={it.id} value={it.id}>{it.name}</option>)}
                </select>
              </td>
              <td><input aria-label={`Quantity, line ${i + 1}`} inputMode="numeric" value={r.qty} style={{ width: 88, minHeight: 44 }} aria-invalid={r.qty && qtyProblem(r.qty) ? true : undefined} onChange={(e) => set(i, "qty", e.target.value)} /></td>
              <td><input aria-label={`Rate, line ${i + 1}`} inputMode="decimal" value={r.rate} placeholder={String(items.find((it) => it.id === r.itemId)?.price ?? "")} style={{ width: 104, minHeight: 44 }} aria-invalid={rateProblem(r.rate) ? true : undefined} onChange={(e) => set(i, "rate", e.target.value)} /></td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className={ph.formRow} style={{ alignItems: "center", marginTop: 12 }}>
        <strong style={{ flex: "0 0 auto" }}>Total {money(total / 100)}</strong>
        <button type="submit" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }}>{busy ? "Saving…" : "Create draft"}</button>
        {problem && <span role="alert" className={ph.dim}>{problem}</span>}
      </div>
    </form>
  );
}

function OrderView({ id, money, tz, onClose, onChanged }: { id: string; money: (n: number | undefined) => string; tz: string | null; onClose: () => void; onChanged: () => void }) {
  const { can } = usePermissions();
  const staffId = getStaffId();
  const [po, setPo] = useState<PharmacyPurchaseOrder | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState<{ kind: "ok" | "err"; text: string } | null>(null);
  const [receiving, setReceiving] = useState(false);
  const keys = useRef(intentKeys());

  const load = useCallback(async () => {
    setError(null);
    try { setPo(await api.get<PharmacyPurchaseOrder>(`/pharmacy/purchase-orders/${id}`)); } catch (e) { setError(errorText(e, "Couldn't load the purchase order.")); }
  }, [id]);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);

  const act = async (verb: "approve" | "send" | "cancel") => {
    if (busy) return;
    setBusy(true); setNote(null);
    try {
      const r = await api.post<PharmacyPurchaseOrder>(`/pharmacy/purchase-orders/${id}/${verb}`, {}, { idempotencyKey: keys.current.get(verb, { id }) });
      keys.current.done(verb);
      setPo(r);
      setNote({ kind: "ok", text: verb === "send" ? sendOutcome(r) : verb === "approve" ? "Approved. It can be sent now." : "Cancelled." });
      onChanged();
    } catch (e) {
      keys.current.done(verb);
      const status = e instanceof ApiError ? e.status : undefined;
      setNote({ kind: "err", text: verb === "send" ? sendFailure(status, e instanceof ApiError ? e.detail : undefined) : reasonText(e, `Couldn't ${verb} the purchase order.`) });
    } finally { setBusy(false); }
  };

  if (error) return <ErrorState message={error} onRetry={() => void load()} />;
  if (!po) return <Skeleton rows={3} label="Loading the purchase order" />;
  return (
    <section className={ph.rule} aria-label="Purchase order" style={{ marginBottom: 16 }}>
      <div className={ph.ruleHead}>
        {po.poNumber ?? "Draft"} · {po.supplierName} · {poStatusLabel(po.status)}
        <button type="button" style={{ marginInlineStart: 12, minHeight: 44 }} onClick={onClose}>Close</button>
      </div>
      <div className={ph.sub} style={{ padding: "0 var(--nb-space-16)" }}>
        {po.sentAt ? `Sent ${formatClinicDate(po.sentAt, undefined, tz)}${po.sentChannel ? ` by ${po.sentChannel === "whatsapp" ? "WhatsApp" : "email"}` : ""}` : po.approvedAt ? `Approved ${formatClinicDate(po.approvedAt, undefined, tz)}` : "Not sent yet"}
        {po.note ? ` · ${po.note}` : ""}
      </div>
      <table className={ph.ruleTable}>
        <thead><tr><th scope="col">Item</th><th scope="col">Ordered</th><th scope="col">Received</th><th scope="col">Rate</th><th scope="col">Amount</th></tr></thead>
        <tbody>
          {(po.lines ?? []).map((l) => (
            <tr key={l.itemId}><td>{l.itemName}</td><td>{l.qty}</td><td>{receivedText(l)}</td><td>{money(l.rate)}</td><td>{money(totalMinor([l]) / 100)}</td></tr>
          ))}
        </tbody>
        <tfoot><tr><th scope="row">Total</th><td colSpan={4}>{money(po.totalAmount)}</td></tr></tfoot>
      </table>
      <div className={ph.formRow} style={{ alignItems: "center", padding: "var(--nb-space-12) var(--nb-space-16)" }}>
        {canApprove(po, staffId, can) && <button type="button" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }} onClick={() => void act("approve")}>Approve</button>}
        {canSend(po, can) && <button type="button" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }} onClick={() => void act("send")}>{busy ? "Working…" : "Send to supplier"}</button>}
        {canReceive(po, can) && !receiving && <button type="button" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }} onClick={() => setReceiving(true)}>Receive delivery</button>}
        {canCancel(po, can) && <button type="button" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }} onClick={() => void act("cancel")}>Cancel order</button>}
        {awaitsApproval(po) && <span className={ph.dim}>Needs approval by someone other than its creator before it can be sent.</span>}
        {note && <span role={note.kind === "err" ? "alert" : "status"} className={ph.dim}>{note.text}</span>}
      </div>
      {receiving && <ReceiveGrid po={po} onClose={() => setReceiving(false)} onPosted={(text) => { setReceiving(false); setNote({ kind: "ok", text }); void load(); onChanged(); }} />}
    </section>
  );
}

/** PHL-027: receive a delivery against the PO. Pre-filled from the open lines; Enter moves down the column; a rate above the PO rate shows a warning. */
function ReceiveGrid({ po, onClose, onPosted }: { po: PharmacyPurchaseOrder; onClose: () => void; onPosted: (text: string) => void }) {
  const tz = useClinicTimeZone();
  const today = clinicToday(tz);
  const [rows, setRows] = useState<ReceiveRow[]>(() => receiveRows(po));
  const [bill, setBill] = useState("");
  const [billDate, setBillDate] = useState(today);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const keys = useRef(intentKeys());
  const lock = useRef(false);
  const grid = useRef<HTMLTableElement>(null);

  const set = (i: number, k: keyof ReceiveRow, v: string) => { setProblem(null); setRows((prev) => prev.map((r, n) => (n === i ? { ...r, [k]: v } : r))); };
  const down = (e: React.KeyboardEvent<HTMLInputElement>, i: number, k: string) => {
    if (e.key !== "Enter") return;
    e.preventDefault();
    grid.current?.querySelector<HTMLInputElement>(`input[data-row="${i + 1}"][data-col="${k}"]`)?.focus();
  };
  const cell = (i: number, k: keyof ReceiveRow, label: string, w: number, extra: React.InputHTMLAttributes<HTMLInputElement> = {}) => (
    <td><input aria-label={`${label}, ${rows[i].itemName}`} data-row={i} data-col={k} value={String(rows[i][k])} style={{ width: w, minHeight: 44 }} onChange={(e) => set(i, k, e.target.value)} onKeyDown={(e) => down(e, i, k)} {...extra} /></td>
  );

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (lock.current) return;
    const p = receiveProblem(bill, billDate, rows, today);
    if (p) { setProblem(p); return; }
    lock.current = true; setBusy(true); setProblem(null);
    const body = receiveBody(bill, billDate, rows);
    try {
      const r = await api.post<{ poStatus?: string; balancesWaiting?: number; lines?: { rateWarning?: boolean; damagedQty?: number }[] }>(`/pharmacy/purchase-orders/${po.id}/receipts`, body, { idempotencyKey: keys.current.get("grn", body) });
      keys.current.done("grn");
      onPosted(receiveOutcome(r));
    } catch (err) {
      keys.current.done("grn");
      const a = err instanceof ApiError ? err : null;
      setProblem(receiveFailure(a?.code ?? String(a?.problem?.type ?? ""), a?.detail));
    } finally { lock.current = false; setBusy(false); }
  };

  if (rows.length === 0) return <EmptyState icon="inbox" title="Nothing left to receive" hint="Every line of this purchase order is fully received." />;
  return (
    <form onSubmit={(e) => void submit(e)} aria-label="Receive delivery" style={{ padding: "var(--nb-space-12) var(--nb-space-16)" }}>
      <div className={ph.formRow} style={{ marginBottom: 12 }}>
        <label>Supplier bill number<input value={bill} maxLength={60} style={{ minHeight: 44, width: "100%" }} onChange={(e) => { setBill(e.target.value); setProblem(null); }} /></label>
        <label>Bill date<input type="date" value={billDate} style={{ minHeight: 44, width: "100%" }} onChange={(e) => { setBillDate(e.target.value); setProblem(null); }} /></label>
      </div>
      <div style={{ overflowX: "auto" }}>
        <table className={ph.ruleTable} ref={grid}>
          <thead><tr><th scope="col">Item</th><th scope="col">Ordered</th><th scope="col">Batch</th><th scope="col">Expiry</th><th scope="col">MRP</th><th scope="col">Rate</th><th scope="col">Qty</th><th scope="col">Free</th><th scope="col">Damaged</th></tr></thead>
          <tbody>
            {rows.map((r, i) => (
              <tr key={r.poLineId}>
                <td>{r.itemName}</td><td>{r.ordered}</td>
                {cell(i, "batchNo", "Batch", 110)}
                {cell(i, "expiryDate", "Expiry", 150, { type: "date" })}
                {cell(i, "mrp", "MRP", 84, { inputMode: "decimal" })}
                <td>
                  <input aria-label={`Rate, ${r.itemName}`} data-row={i} data-col="rate" inputMode="decimal" value={r.rate} style={{ width: 84, minHeight: 44 }} onChange={(e) => set(i, "rate", e.target.value)} onKeyDown={(e) => down(e, i, "rate")} />
                  {isReceived(r) && rateWarning(r) && <div role="status" className={ph.dim}>Above PO rate{variancePct(r) != null ? ` by ${variancePct(r)}%` : ""}</div>}
                </td>
                {cell(i, "qty", "Quantity", 72, { inputMode: "numeric" })}
                {cell(i, "freeQty", "Free quantity", 72, { inputMode: "numeric" })}
                {cell(i, "damagedQty", "Damaged quantity", 72, { inputMode: "numeric" })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className={ph.formRow} style={{ alignItems: "center", marginTop: 12 }}>
        <button type="submit" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }}>{busy ? "Posting…" : "Post delivery"}</button>
        <button type="button" disabled={busy} style={{ flex: "0 0 auto", minHeight: 44 }} onClick={onClose}>Cancel</button>
        <span className={ph.dim}>Damaged units go to quarantine. A line left at quantity 0 is not received.</span>
        {problem && <span role="alert" className={ph.dim}>{problem}</span>}
      </div>
    </form>
  );
}
