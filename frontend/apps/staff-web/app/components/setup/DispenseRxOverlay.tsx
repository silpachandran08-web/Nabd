"use client";

import { useEffect, useMemo, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { formatMoney } from "@nabd/i18n/format";
import type { PharmacyItemIndexEntry, QuoteResponse } from "@nabd/api-client/generated";
import Dialog from "../ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText, intentKeys } from "../../lib/api";
import { usePermissions } from "../../lib/usePermissions";
import { buildIndex, searchIndex, type PosIndex } from "../../(clinic)/pharmacy/pos/posIndex";
import { batchChip, batchExpired, canDispense, dispenseBody, pickable, quoteLines, rowsFrom, rowState, unresolved, type Equivalent, type Proposal, type Row, type ShelfBatch } from "./dispenseLogic";
import { clinicToday } from "../../lib/clinicTime";
import styles from "./dispenseRx.module.css";

type Done = { dispenseId: string; invoiceId: string; invoiceNumber: string; status: string };

/** PHL-014 (prototype overlay:dispenserx): one screen from a verified e-Rx to a pre-filled bill. The lines come from
 * GET /pharmacy/dispenses/proposal (item, sig-derived quantity, FEFO batch chips); a line with no item is highlighted
 * "choose item"; Dispense & bill (Enter) is one POST /pharmacy/dispenses that commits invoice, batches and stock together,
 * then the 80 mm receipt prints. Totals and tax are the server's (POST /billing/quotes). */
export default function DispenseRxOverlay({ entryId, onClose }: { entryId: string; onClose: () => void }) {
  const t = useTranslations("checkout.dispense");
  const { can } = usePermissions();
  const canQuote = can("billing:view");
  const canPay = can("billing:edit") && canQuote;
  const [proposal, setProposal] = useState<Proposal | null>(null);
  const [rows, setRows] = useState<Row[]>([]);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [quote, setQuote] = useState<QuoteResponse | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState<Done | null>(null);
  const [receiptUrl, setReceiptUrl] = useState<string | null>(null);
  const [picking, setPicking] = useState<string | null>(null);
  const [shelf, setShelf] = useState<{ rowId: string; batches: ShelfBatch[] | null; error: boolean } | null>(null); // PHL-006: "change batch"
  const today = clinicToday();
  const [query, setQuery] = useState("");
  const [index, setIndex] = useState<PosIndex | null>(null);
  const keys = useRef(intentKeys()); // one Idempotency-Key per dispense: a retry after a timeout cannot dispense twice
  const frame = useRef<HTMLIFrameElement>(null);

  async function load() {
    setLoadError(null);
    try {
      const p = await api.get<Proposal>(`/pharmacy/dispenses/proposal?worklistEntryId=${encodeURIComponent(entryId)}`);
      if (p.status === "new") await api.post(`/pharmacy/worklist/${entryId}/claim`, {}); // starting is part of the one action
      setProposal(p);
      setRows(rowsFrom(p.lines));
    } catch (e) {
      setLoadError(e instanceof ApiError && e.detail ? e.detail : errorText(e, t("loadFailed")));
    }
  }
  useEffect(() => { void Promise.resolve().then(load); }, [entryId]); // eslint-disable-line react-hooks/exhaustive-deps

  const lines = useMemo(() => quoteLines(rows), [rows]);
  const linesKey = JSON.stringify(lines);
  useEffect(() => {
    if (!canQuote || lines.length === 0) return; // no lines: `totals` below ignores the last quote
    const ctl = new AbortController();
    api.post<QuoteResponse>("/billing/quotes", { lines }, { signal: ctl.signal }).then(setQuote).catch(() => { if (!ctl.signal.aborted) setQuote(null); });
    return () => ctl.abort();
  }, [linesKey, canQuote]); // eslint-disable-line react-hooks/exhaustive-deps

  const patch = (id: string, p: Partial<Row>) => setRows((prev) => prev.map((r) => (r.prescriptionItemId === id ? { ...r, ...p } : r)));
  async function startPicking(id: string) {
    setPicking(id);
    setQuery("");
    if (!index) setIndex(buildIndex(await api.get<PharmacyItemIndexEntry[]>("/pharmacy/items/index").catch(() => [])));
  }
  async function startBatchChoice(r: Row) {
    if (!r.itemId) return;
    setShelf({ rowId: r.prescriptionItemId, batches: null, error: false });
    try {
      const b = await api.get<ShelfBatch[]>(`/pharmacy/items/${r.itemId}/batches`);
      setShelf({ rowId: r.prescriptionItemId, batches: b, error: false });
    } catch { setShelf({ rowId: r.prescriptionItemId, batches: null, error: true }); }
  }
  /** PHL-016: swap in a stocked equivalent; consent and reason are asked on the line before it can be billed. */
  function substitute(id: string, e: Equivalent) {
    const row = rows.find((r) => r.prescriptionItemId === id);
    patch(id, { qty: row?.qty || row?.remainingQty || 1, itemId: e.itemId, itemName: e.name, chargeCode: e.chargeCode, unitPrice: e.price, inStock: e.onHand > 0, batches: [], pick: null, sub: { consent: false, reason: "" }, substitutes: [] });
  }
  function choose(id: string, item: { id: string; code: string; name: string; price: number; onHand: number }) {
    const row = rows.find((r) => r.prescriptionItemId === id);
    patch(id, { qty: row?.qty || row?.remainingQty || 1, itemId: item.id, itemName: item.name, chargeCode: item.code, unitPrice: item.price, inStock: item.onHand > 0, batches: [], pick: null, sub: null });
    setPicking(null);
  }

  const totals = lines.length > 0 ? quote?.totals : undefined;
  const currency = quote?.currency ?? "INR";
  const money = (minor: number | undefined) => formatMoney(minor ?? 0, currency, { minor: true });
  const ready = canDispense(rows) && !busy && !done && (!canQuote || !!totals || lines.length === 0);

  async function dispense() {
    if (!ready || !proposal) return;
    setBusy(true);
    setError(null);
    try {
      const body = dispenseBody(entryId, rows, canPay ? totals?.totalMinor : undefined);
      const res = await api.post<Done>("/pharmacy/dispenses", body, { idempotencyKey: keys.current.get("dispense", body) });
      keys.current.done("dispense");
      setDone(res);
      if (canQuote) {
        api.get<Blob>(`/billing/invoices/${res.invoiceId}/document?layout=thermal80&kind=invoice`, { as: "blob" })
          .then((pdf) => setReceiptUrl(URL.createObjectURL(pdf))) // the frame prints itself once the PDF is in it
          .catch(() => setError(t("receiptFailed")));
      }
    } catch (e) {
      setError(e instanceof ApiError && e.detail ? e.detail : errorText(e, t("dispenseFailed")));
    } finally {
      setBusy(false);
    }
  }
  const printReceipt = () => { try { frame.current?.contentWindow?.print(); } catch { /* the "Open receipt" link stays */ } };
  useEffect(() => () => { if (receiptUrl) URL.revokeObjectURL(receiptUrl); }, [receiptUrl]);

  // Enter = Dispense & bill, except inside the item search (Enter there picks a result) and on buttons (their own click).
  function onKeyDown(e: React.KeyboardEvent) {
    const el = e.target as HTMLElement;
    if (e.key !== "Enter" || e.nativeEvent.isComposing || el.closest("button, a, [data-search]")) return;
    e.preventDefault();
    void dispense();
  }

  const hits = picking && index && query.trim() ? searchIndex(index, query) : [];

  return (
    <Dialog title={t("title")} onClose={onClose} size="lg">
      <div onKeyDown={onKeyDown}>
        {!proposal && !loadError && <Skeleton rows={4} label={t("loading")} />}
        {loadError && <ErrorState message={loadError} onRetry={() => void load()} />}
        {proposal && rows.length === 0 && <EmptyState icon="check" title={t("nothingLeft")} />}
        {proposal && rows.length > 0 && !done && (
          <>
            {proposal.patientName && <p className={styles.msg}>{proposal.patientName}</p>}
            <table className={styles.table}>
              <thead><tr><th scope="col">{t("colDrug")}</th><th scope="col">{t("colItem")}</th><th scope="col">{t("colRemaining")}</th><th scope="col">{t("colQty")}</th><th scope="col">{t("colPrice")}</th></tr></thead>
              <tbody>
                {rows.map((r) => {
                  const s = rowState(r);
                  return (
                    <tr key={r.prescriptionItemId} className={s === "choose" ? styles.choose : s === "skipped" ? styles.skipped : undefined} data-state={s}>
                      <td>{r.drugName}{r.sig && <span className={styles.sig}>{r.sig}</span>}</td>
                      <td>
                        {s === "skipped" ? (
                          <input className={styles.input} aria-label={t("reason")} placeholder={t("reason")} value={r.reason} onChange={(e) => patch(r.prescriptionItemId, { reason: e.target.value })} />
                        ) : s === "nothing-left" ? t("alreadyDone") : picking === r.prescriptionItemId ? (
                          <div data-search>
                            <input className={styles.input} autoFocus aria-label={t("searchItem")} placeholder={t("searchItem")} value={query} onChange={(e) => setQuery(e.target.value)}
                                   onKeyDown={(e) => { if (e.key === "Enter" && hits[0]) { e.preventDefault(); choose(r.prescriptionItemId, hits[0]); } }} />
                            <ul className={styles.pick}>{hits.map((h) => <li key={h.id}><button type="button" onClick={() => choose(r.prescriptionItemId, h)}>{h.name} · {h.onHand}</button></li>)}</ul>
                          </div>
                        ) : (
                          <>
                            {r.itemName ?? <strong>{t("chooseItem")}</strong>}{" "}
                            <button type="button" className={styles.secondary} onClick={() => void startPicking(r.prescriptionItemId)}>{r.itemName ? t("change") : t("chooseItem")}</button>
                            {s === "out-of-stock" && <span className={styles.err}> {t("outOfStock")}</span>}
                            {(s === "out-of-stock" || s === "choose") && !r.sub && !r.noSubstitution && (r.substitutes ?? []).length > 0 && (
                              <div className={styles.chips} aria-label={t("substitutes")}>
                                {(r.substitutes ?? []).map((e) => <button key={e.itemId} type="button" className={styles.secondary} onClick={() => substitute(r.prescriptionItemId, e)}>{t("substituteWith", { name: e.name })}</button>)}
                              </div>
                            )}
                            {r.sub && (
                              <div data-testid="substitution">
                                <label className={styles.sig}>
                                  <input type="checkbox" checked={r.sub.consent} onChange={(e) => patch(r.prescriptionItemId, { sub: { ...r.sub!, consent: e.target.checked } })} /> {t("substitutionConsent")}
                                </label>
                                <input className={styles.input} aria-label={t("substitutionReason")} placeholder={t("substitutionReason")} value={r.sub.reason} onChange={(e) => patch(r.prescriptionItemId, { sub: { ...r.sub!, reason: e.target.value } })} />
                              </div>
                            )}
                            {r.batches.length > 0 && <div className={styles.chips} aria-label={t("batches")}>{r.batches.map((b) => <span key={b.batchId} className={styles.chip}>{batchChip(b)}{b.warning === "expires-mid-course" && <strong className={styles.err}> · {t("midCourse")}</strong>}</span>)}</div>}
                            {r.pick && <div className={styles.chips}><span className={styles.chip}>{r.pick.label}</span></div>}
                            {s === "ready" && (
                              <>
                                <button type="button" className={styles.secondary} onClick={() => (shelf?.rowId === r.prescriptionItemId ? setShelf(null) : void startBatchChoice(r))}>{t("changeBatch")}</button>
                                {r.pick && <input className={styles.input} aria-label={t("batchReason")} placeholder={t("batchReason")} value={r.pick.reason} onChange={(e) => patch(r.prescriptionItemId, { pick: { ...r.pick!, reason: e.target.value } })} />}
                                {shelf?.rowId === r.prescriptionItemId && (
                                  <ul className={styles.pick} aria-label={t("changeBatch")}>
                                    {shelf.error && <li role="alert" className={styles.err}>{t("loadFailed")}</li>}
                                    {!shelf.batches && !shelf.error && <li>{t("loading")}</li>}
                                    {r.pick && <li><button type="button" onClick={() => { patch(r.prescriptionItemId, { pick: null }); setShelf(null); }}>{t("useFefo")}</button></li>}
                                    {shelf.batches?.filter((b) => b.qtyOnHand > 0).map((b) => {
                                      const locked = batchExpired(b, today);
                                      const ok = pickable(b, today, r.qty);
                                      return (
                                        <li key={b.batchId}>
                                          <button type="button" disabled={!ok} aria-label={`${b.batchNo ?? "batch"}${locked ? ` ${t("expired")}` : ""}`}
                                                  onClick={() => { patch(r.prescriptionItemId, { pick: { batchId: b.batchId, label: `${b.batchNo ?? "OPENING"} · ${b.expiryDate ?? "—"}`, reason: r.pick?.reason ?? "" } }); setShelf(null); }}>
                                            {locked && <svg width="14" height="14" viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth="2"><rect x="5" y="11" width="14" height="9" rx="2" /><path d="M8 11V8a4 4 0 018 0v3" /></svg>} {b.batchNo ?? "OPENING"} · {b.expiryDate ?? "—"} ×{b.qtyOnHand}{locked && ` · ${t("expired")}`}{!locked && b.qtyOnHand < r.qty && ` · ${t("batchShort", { n: b.qtyOnHand })}`}
                                          </button>
                                        </li>
                                      );
                                    })}
                                  </ul>
                                )}
                              </>
                            )}
                          </>
                        )}
                        {s !== "nothing-left" && (
                          <label className={styles.sig}>
                            <input type="checkbox" checked={r.skip} onChange={(e) => patch(r.prescriptionItemId, { skip: e.target.checked })} /> {t("notDispensed")}
                          </label>
                        )}
                      </td>
                      <td>{r.remainingQty}</td>
                      <td>{s === "ready" || s === "out-of-stock" ? (
                        <input className={styles.qty} type="number" min={1} max={r.remainingQty} aria-label={t("colQty")} value={r.qty || ""}
                               onChange={(e) => patch(r.prescriptionItemId, { qty: Math.max(0, Math.floor(Number(e.target.value) || 0)) })} />
                      ) : null}{r.packSize && s === "ready" ? <span className={styles.sig}>{t("pack", { n: r.packSize })}</span> : null}</td>
                      <td>{r.unitPrice != null && s === "ready" ? formatMoney(r.unitPrice * r.qty, currency) : ""}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
            {canQuote && (
              <div className={styles.totals} aria-live="polite">
                <span>{t("subtotal")}</span><span>{totals ? money(totals.subtotalMinor) : "—"}</span>
                <span>{t("tax")}</span><span>{totals ? money(totals.taxMinor) : "—"}</span>
                <span className={styles.totalMain}>{t("total")}</span><span className={styles.totalMain} data-testid="dispense-total">{totals ? money(totals.totalMinor) : "—"}</span>
              </div>
            )}
            {rows.some(unresolved) && <p className={styles.msg} role="status">{t("unresolved")}</p>}
            {error && <p className={`${styles.msg} ${styles.err}`} role="alert">{error}</p>}
            <div className={styles.actions}>
              <button type="button" className={styles.primary} disabled={!ready} onClick={() => void dispense()} aria-keyshortcuts="Enter">
                {busy ? t("dispensing") : t("dispenseBill")} <kbd className={styles.kbd}>Enter</kbd>
              </button>
              <button type="button" className={styles.secondary} onClick={onClose}>{t("close")}</button>
            </div>
          </>
        )}
        {done && (
          <div role="status" data-testid="dispense-done">
            <h3>{t("done", { number: done.invoiceNumber })}</h3>
            {done.status === "partially_dispensed" && <p className={styles.msg}>{t("partial")}</p>}
            {error && <p className={`${styles.msg} ${styles.err}`} role="alert">{error}</p>}
            {receiptUrl && <iframe ref={frame} className={styles.receipt} src={receiptUrl} title={t("receipt")} onLoad={printReceipt} />}
            <div className={styles.actions}>
              {receiptUrl && <button type="button" className={styles.secondary} onClick={printReceipt}>{t("printReceipt")}</button>}
              <button type="button" className={styles.primary} autoFocus onClick={onClose}>{t("close")}</button>
            </div>
          </div>
        )}
      </div>
    </Dialog>
  );
}
