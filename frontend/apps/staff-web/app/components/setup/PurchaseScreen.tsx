"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import ph from "./pharmacy.module.css";
import PurchaseOrders from "./PurchaseOrders";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText, intentKeys } from "../../lib/api";
import { EMPTY_SUPPLIER, orderLines, qtyProblem, supplierBody, supplierProblem, taxIds, type SupplierDraft } from "../../lib/purchase";
import type { PharmacyPurchaseOrder, PharmacyPurchaseOrders, PharmacyReorderSuggestions, PharmacySupplier } from "@nabd/api-client/generated";

/** PHL-025: reorder suggestions grouped by supplier (editable quantities, one draft PO per supplier) and the supplier list. */
export default function PurchaseScreen() {
  const [tab, setTab] = useState<"suggestions" | "orders" | "suppliers">("suggestions");
  const [openPo, setOpenPo] = useState<string | null>(null); // a PO just drafted from the suggestions opens on the orders tab
  const [suppliers, setSuppliers] = useState<PharmacySupplier[] | null>(null);
  const [supError, setSupError] = useState<string | null>(null);

  const loadSuppliers = useCallback(async () => {
    setSupError(null);
    try { setSuppliers(await api.get<PharmacySupplier[]>("/pharmacy/suppliers")); } catch (e) { setSupError(errorText(e, "Couldn't load the suppliers.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(() => loadSuppliers()); }, [loadSuppliers]);

  return (
    <>
      <div role="tablist" aria-label="Purchase" className={ph.formRow} style={{ marginBottom: 16 }}>
        {(["suggestions", "orders", "suppliers"] as const).map((t) => (
          <button key={t} role="tab" aria-selected={tab === t} className={ph.stepBtn} style={{ width: "auto", height: 44, padding: "0 16px" }} onClick={() => setTab(t)}>
            {t === "suggestions" ? "Reorder suggestions" : t === "orders" ? "Purchase orders" : "Suppliers"}
          </button>
        ))}
      </div>
      {tab === "suggestions" ? <Suggestions suppliers={suppliers ?? []} onCreated={(id) => { setOpenPo(id); setTab("orders"); }} /> : tab === "orders" ? (
        <PurchaseOrders suppliers={suppliers ?? []} openId={openPo} onOpened={() => setOpenPo(null)} />
      ) : (
        <Suppliers rows={suppliers} error={supError} onRetry={() => void loadSuppliers()} onAdded={() => void loadSuppliers()} />
      )}
    </>
  );
}

function Suggestions({ suppliers, onCreated }: { suppliers: PharmacySupplier[]; onCreated: (firstPoId: string) => void }) {
  const [data, setData] = useState<PharmacyReorderSuggestions | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [edits, setEdits] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const [created, setCreated] = useState<PharmacyPurchaseOrder[]>([]);
  const keys = useRef(intentKeys()); // one Idempotency-Key per set of lines: a retry after a timeout cannot draft the POs twice

  const load = useCallback(async () => {
    setError(null);
    try { setData(await api.get<PharmacyReorderSuggestions>("/pharmacy/reorder-suggestions")); setEdits({}); } catch (e) { setError(errorText(e, "Couldn't load the reorder suggestions.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);

  const groups = data?.groups ?? [];
  const lines = orderLines(groups, edits);
  const badEdit = Object.values(edits).some((v) => qtyProblem(v));

  const createPos = async () => {
    setBusy(true); setProblem(null);
    try {
      const r = await api.post<PharmacyPurchaseOrders>("/pharmacy/purchase-orders", { lines }, { idempotencyKey: keys.current.get("pos", { lines }) });
      keys.current.done("pos");
      setCreated(r.orders ?? []);
      await load();
      if (r.orders?.[0]?.id) onCreated(r.orders[0].id);
    } catch (e) { setProblem(errorText(e, "Couldn't create the purchase orders.")); }
    finally { setBusy(false); }
  };

  const assign = async (itemId: string, supplierId: string) => {
    try {
      await api.put(`/pharmacy/items/${itemId}/supplier`, { supplierId });
      await load();
    } catch (e) { setProblem(errorText(e, "Couldn't set the supplier.")); }
  };

  return (
    <>
      {created.length > 0 && (
        <section aria-label="Draft purchase orders" className={ph.rule}>
          <div className={ph.ruleHead}>{created.length} draft purchase order{created.length === 1 ? "" : "s"} created</div>
          <table className={ph.ruleTable}>
            <thead><tr><th scope="col">Supplier</th><th scope="col">Tax id</th><th scope="col">Drug licence</th><th scope="col">Terms</th><th scope="col">Lines</th></tr></thead>
            <tbody>
              {created.map((o) => (
                <tr key={o.id}><td>{o.supplierName}</td><td>{taxIds(o)}</td><td>{o.drugLicence ?? "—"}</td><td>{o.paymentTermsDays} days</td><td>{o.lines?.length ?? 0}</td></tr>
              ))}
            </tbody>
          </table>
        </section>
      )}
      {error ? <ErrorState message={error} onRetry={() => void load()} /> : data === null ? <Skeleton rows={4} label="Loading the reorder suggestions" /> : groups.length === 0 ? (
        <EmptyState icon="inbox" title="Nothing to reorder" hint="Items with a reorder level appear here when stock plus what is on order will not cover their 30-day sales over the lead time." />
      ) : (
        <>
          {groups.map((g) => (
            <section key={g.supplierId ?? "none"} className={ph.rule} aria-label={g.supplierName ?? "No supplier"}>
              <div className={ph.ruleHead}>{g.supplierName ?? "No supplier set"}{!g.supplierId && <span className={ph.dim}> · pick a supplier to order these</span>}</div>
              <table className={ph.ruleTable}>
                <thead><tr><th scope="col">Item</th><th scope="col">On hand</th><th scope="col">On order</th><th scope="col">Per day</th><th scope="col">Lead</th><th scope="col">Pack</th><th scope="col">Order qty</th></tr></thead>
                <tbody>
                  {(g.lines ?? []).map((l) => {
                    const id = l.itemId ?? "";
                    const v = edits[id] ?? String(l.suggestedQty ?? 0);
                    return (
                      <tr key={id}>
                        <td>{l.itemName}<div className={ph.sub}>Reorder level {l.reorderLevel}</div></td>
                        <td>{l.onHand}</td><td>{l.onOrder}</td><td>{l.velocity}</td><td>{l.leadTimeDays} d</td><td>{l.packSize}</td>
                        <td>
                          {g.supplierId ? (
                            <input aria-label={`Order quantity for ${l.itemName}`} inputMode="numeric" value={v} style={{ width: 72, minHeight: 44 }}
                              aria-invalid={qtyProblem(v) ? true : undefined} onChange={(e) => setEdits({ ...edits, [id]: e.target.value })} />
                          ) : suppliers.length > 0 ? (
                            <select aria-label={`Supplier for ${l.itemName}`} defaultValue="" style={{ minHeight: 44 }} onChange={(e) => e.target.value && void assign(id, e.target.value)}>
                              <option value="" disabled>Supplier…</option>
                              {suppliers.filter((s) => s.active).map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
                            </select>
                          ) : <span className={ph.dim}>{l.suggestedQty}</span>}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </section>
          ))}
          <div className={ph.formRow} style={{ alignItems: "center" }}>
            <button type="button" style={{ flex: "0 0 auto", minHeight: 44 }} disabled={busy || badEdit || lines.length === 0} onClick={() => void createPos()}>
              {busy ? "Creating…" : `Create POs (${new Set(lines.map((l) => l.supplierId)).size})`}
            </button>
            {badEdit && <span className={ph.dim}>Quantities are whole numbers.</span>}
            {problem && <span role="alert" className={ph.dim}>{problem}</span>}
          </div>
        </>
      )}
    </>
  );
}

function Suppliers({ rows, error, onRetry, onAdded }: { rows: PharmacySupplier[] | null; error: string | null; onRetry: () => void; onAdded: () => void }) {
  const [draft, setDraft] = useState<SupplierDraft>(EMPTY_SUPPLIER);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const keys = useRef(intentKeys()); // one key per supplier draft: a retried save replays instead of a 409
  const field = (k: keyof SupplierDraft, label: string, extra: React.InputHTMLAttributes<HTMLInputElement> = {}) => (
    <label>{label}<input value={draft[k]} onChange={(e) => setDraft({ ...draft, [k]: e.target.value })} style={{ minHeight: 44, width: "100%" }} {...extra} /></label>
  );

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    const p = supplierProblem(draft);
    if (p) { setProblem(p); return; }
    setBusy(true); setProblem(null);
    try {
      await api.post("/pharmacy/suppliers", supplierBody(draft), { idempotencyKey: keys.current.get("supplier", supplierBody(draft)) });
      keys.current.done("supplier");
      setDraft(EMPTY_SUPPLIER);
      onAdded();
    } catch (err) { setProblem(errorText(err, "Couldn't save the supplier.")); }
    finally { setBusy(false); }
  };

  return (
    <>
      <form className={ph.formRow} onSubmit={(e) => void save(e)} style={{ marginBottom: 16, alignItems: "end" }} aria-label="Add supplier">
        {field("name", "Name")}{field("gstin", "GSTIN")}{field("vatNo", "VAT number")}{field("drugLicence", "Drug licence")}{field("phone", "Phone", { type: "tel" })}{field("email", "Email", { type: "email" })}
        {field("paymentTermsDays", "Payment terms (days)", { inputMode: "numeric" })}{field("leadTimeDays", "Lead time (days)", { inputMode: "numeric" })}
        <button type="submit" disabled={busy} style={{ minHeight: 44 }}>Add supplier</button>
        {problem && <span role="alert" className={ph.dim}>{problem}</span>}
      </form>
      {error ? <ErrorState message={error} onRetry={onRetry} /> : rows === null ? <Skeleton rows={3} label="Loading the suppliers" /> : rows.length === 0 ? (
        <EmptyState icon="inbox" title="No suppliers yet" hint="Add one above, then set it as the preferred supplier of an item." />
      ) : (
        <div className={ph.rule}>
          <table className={ph.ruleTable}>
            <thead><tr><th scope="col">Supplier</th><th scope="col">Tax id</th><th scope="col">Drug licence</th><th scope="col">Contact</th><th scope="col">Terms</th><th scope="col">Lead</th></tr></thead>
            <tbody>
              {rows.map((s) => (
                <tr key={s.id}><td>{s.name}</td><td>{taxIds(s)}</td><td>{s.drugLicence ?? "—"}</td><td>{[s.phone, s.email].filter(Boolean).join(" · ") || "—"}</td><td>{s.paymentTermsDays} days</td><td>{s.leadTimeDays} d</td></tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}
