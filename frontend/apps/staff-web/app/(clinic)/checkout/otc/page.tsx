"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import styles from "../checkout.module.css";
import { formatMoney, PAYMENT_METHODS, taxRegime } from "@nabd/domain";
import { useTranslations } from "next-intl";
import { usePaymentMethodLabel } from "../../../lib/paymentMethodText";
import { can } from "../../../lib/permissions";
import { getIdentity } from "../../../lib/session";
import AccessGate from "../../../components/ui/AccessGate";
import BillingStatePill from "../../../components/ui/BillingStatePill";
import StockPill, { stockErrorMessage } from "../../../components/ui/StockPill";
import StatusPill from "../../../components/ui/StatusPill";
import RxLinkPicker from "../../../components/checkout/RxLinkPicker";
import PaperRxDialog, { type PaperRxLink } from "../../../components/checkout/PaperRxDialog";
import { rxErrorMessage, unlinkedRx } from "../../../components/checkout/rxLink";
import ScheduleAckDialog from "../../../components/checkout/ScheduleAckDialog";
import { ackRefusedCode } from "../../../components/checkout/scheduleAck";
import { useQuote, ZERO_TOTALS } from "../../../lib/quote";
import { api, ApiError, errorText, intentKeys } from "../../../lib/api";
import { PaymentRecoveryBanner, usePaymentRecovery } from "../../../components/checkout/usePaymentRecovery";
import { usePriceReasons } from "../../../components/checkout/priceReasons";
import ApprovalBanner from "../../../components/checkout/ApprovalBanner";
import ReturnDialog from "../../../components/checkout/ReturnDialog";
import returnStyles from "../../../components/checkout/pharmacyReturn.module.css";
import { bannerApproval, needsApproval, type DiscountApproval } from "../../../components/checkout/discountApproval";
import { useLiveRefresh } from "../../../lib/live";
import { uuidv7 } from "@nabd/api-client";
import type { Charge, Invoice, LineItem, OtcContext, RxLine } from "@nabd/api-client/types";

// NB-186: a counter sale — no patient record, no queue token (GET /billing/otc-charges, POST /billing/otc-checkout).


// A counter sale exists only to create an invoice (POST /billing/otc-checkout needs billing:create),
// so the whole route is gated on that grant, matching the Arrivals entry button (PHA-016). The gate
// also keeps can() below out of the server render.
export default function OtcCheckoutPage() {
  const tr = useTranslations("checkout.otc");
  return (
    <AccessGate permission="billing:create" surface={tr("surface")}>
      <OtcCheckoutInner />
    </AccessGate>
  );
}

function OtcCheckoutInner() {
  const tr = useTranslations("checkout.otc");
  const tv = useTranslations("checkout.visit");
  const methodLabel = usePaymentMethodLabel();
  const router = useRouter();
  const region = getIdentity()?.tenantRegion;
  const canCheckout = can("billing:create"); // the API requires billing:create; absent otherwise
  const canPay = can("billing:edit"); // POST /billing/invoices/{id}/payments requires billing:edit
  const canDiscount = can("billing.discount"); // REC-043: input absent, and discount not sent, without it
  const canReturn = can("billing:edit"); // PHL-011: POST /pharmacy/returns and GET /pharmacy/returns/bill need billing:edit
  const canPaperRx = can("pharmacy:dispense"); // PHL-020: every /pharmacy/paper-prescriptions call needs it; absent otherwise
  const [returning, setReturning] = useState(false);

  const [context, setContext] = useState<OtcContext | null>(null);
  const [invoice, setInvoice] = useState<Invoice | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [forbidden, setForbidden] = useState(false);

  const [items, setItems] = useState<(LineItem & { paperRxLineId?: string; scheduleAckReason?: string })[]>([]);
  // PHL-023: the line the server refused for a missing second confirmation (this screen may run without the pharmacy rules)
  const [ackFor, setAckFor] = useState<string | null>(null);
  const [category, setCategory] = useState("All");
  const [discount, setDiscount] = useState("0");
  const [discountReason, setDiscountReason] = useState(""); // FIN-018: every discount carries a coded reason
  const reasons = usePriceReasons();
  const [creating, setCreating] = useState(false);
  const [createError, setCreateError] = useState<string | null>(null);
  const [linking, setLinking] = useState<string | null>(null); // PHL-001: chargeCode whose prescription picker is open
  const [links, setLinks] = useState<Record<string, RxLine>>({}); // chargeCode -> the signed line it is billed against
  const [paperFor, setPaperFor] = useState<{ code: string; itemId: string } | null>(null); // PHL-020: the line whose "Paper Rx" dialog is open
  const [paperLinks, setPaperLinks] = useState<Record<string, PaperRxLink>>({}); // chargeCode -> the recorded paper prescription

  const [method, setMethod] = useState("cash");
  const [amount, setAmount] = useState("");
  const [recording, setRecording] = useState(false);
  const { phase: payPhase, pay } = usePaymentRecovery(invoice, setInvoice);
  const [paymentError, setPaymentError] = useState<string | null>(null);

  const keys = useRef(intentKeys()); // Idempotency-Key per user intent: reused when the same sale/payment is re-sent
  // FIN-018: this sale's id for an owner approval (S18-BUG-7); a new one after each issued sale
  const [draftId, setDraftId] = useState(() => uuidv7());
  const [approval, setApproval] = useState<DiscountApproval | null>(null);
  const canApprove = can("billing:approve"); // 'Enter owner PIN'
  const loadApproval = useCallback(async () => {
    const res = await api.get<{ items: DiscountApproval[] }>(`/billing/discount-approvals?invoiceDraftId=${draftId}`).catch(() => null);
    if (res) setApproval(bannerApproval(res.items));
  }, [draftId]);
  useLiveRefresh(["discount-approvals"], () => (approval ? loadApproval() : undefined)); // the owner's decision lands here

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setContext(await api.get<OtcContext>("/billing/otc-charges"));
    } catch (e) {
      if (e instanceof ApiError && e.status === 403) setForbidden(true);
      // PHA-010: 409 otc-not-available (pharmacy mode is external) - show the server detail.
      else if (e instanceof ApiError && e.status === 409) setError(e.detail || tr("modeUnavailable"));
      else setError(e instanceof ApiError ? tr("loadFailed") : tv("unreachable"));
    } finally {
      setLoading(false);
    }
  }, [tr, tv]);

  useEffect(() => {
    void Promise.resolve().then(load);
  }, [load]);

  function addCharge(charge: Charge) {
    setItems((prev) => {
      const existing = prev.find((i) => i.chargeCode === charge.code);
      if (existing) {
        if (charge.stockQty != null && existing.quantity >= charge.stockQty) return prev; // PHA-011: cap at stock
        return prev.map((i) => (i.chargeCode === charge.code ? { ...i, quantity: i.quantity + 1 } : i));
      }
      return [...prev, { chargeCode: charge.code, chargeName: charge.name, category: charge.category, quantity: 1, unitPrice: charge.baseAmount, taxRatePercent: charge.taxRatePercent }];
    });
    if (charge.isRx && !links[charge.code] && !paperLinks[charge.code]) setLinking(charge.code); // PHL-001: adding an Rx item opens the picker
  }

  function link(code: string, line: RxLine) {
    setLinks((prev) => ({ ...prev, [code]: line }));
    setItems((prev) => prev.map((i) => (i.chargeCode === code ? { ...i, prescriptionItemId: line.prescriptionItemId } : i)));
    setLinking(null);
  }

  function openPaper(code: string) {
    const itemId = context?.charges.find((c) => c.code === code)?.id;
    if (!itemId) return;
    setLinking(null);
    setPaperFor({ code, itemId });
  }

  function linkPaper(code: string, paper: PaperRxLink) {
    setPaperLinks((prev) => ({ ...prev, [code]: paper }));
    setItems((prev) => prev.map((i) => (i.chargeCode === code ? { ...i, paperRxLineId: paper.paperRxLineId } : i)));
    setPaperFor(null);
    setLinking(null);
  }

  function setQty(code: string, qty: number) {
    const stock = context?.charges.find((c) => c.code === code)?.stockQty;
    if (stock != null && qty > stock) return; // PHA-011: cap at stock
    if (qty <= 0) {
      setItems((prev) => prev.filter((i) => i.chargeCode !== code));
      setLinks((prev) => Object.fromEntries(Object.entries(prev).filter(([k]) => k !== code)));
      setPaperLinks((prev) => Object.fromEntries(Object.entries(prev).filter(([k]) => k !== code)));
      if (linking === code) setLinking(null);
      if (paperFor?.code === code) setPaperFor(null);
      return;
    }
    setItems((prev) => prev.map((i) => (i.chargeCode === code ? { ...i, quantity: qty } : i)));
  }

  const discountNum = canDiscount ? Math.max(0, Number(discount) || 0) : 0;
  // FIN-008 / FEF-037: totals are the server's quote; no tax or rounding maths here
  const qs = useQuote(items.length > 0 ? { lines: items.map((i) => ({ chargeCode: i.chargeCode, quantity: i.quantity })),
    ...(discountNum > 0 ? { discounts: [{ kind: "amount", value: discountNum, reasonCode: discountReason }] } : {}) } : null, tv("quoteFailed"));
  const totals = qs.quote?.totals ?? ZERO_TOTALS;
  const subtotal = totals.subtotalMinor, tax = totals.taxMinor, roundOff = totals.roundOffMinor, previewTotal = totals.totalMinor;
  const money = (minor: number) => formatMoney(minor, context?.currency, { minor: true });
  const waitingForRx = unlinkedRx(items, context?.charges ?? []);

  async function submitCheckout() {
    setCreateError(null);
    if (items.length === 0) {
      setCreateError(tv("addOneCharge"));
      return;
    }
    if (discountNum > 0 && !discountReason) {
      setCreateError(tr("discountReasonMissing"));
      return;
    }
    setCreating(true);
    try {
      const body = {
        lineItems: items.map((i) => ({ chargeCode: i.chargeCode, chargeName: i.chargeName, category: i.category, quantity: i.quantity, unitPrice: i.unitPrice, taxRatePercent: i.taxRatePercent,
          ...(i.prescriptionItemId ? { prescriptionItemId: i.prescriptionItemId } : {}),
          ...(i.paperRxLineId ? { paperRxLineId: i.paperRxLineId } : {}),
          ...(i.scheduleAckReason ? { scheduleAckReason: i.scheduleAckReason } : {}) })),
        ...(canDiscount && discountNum > 0 ? { discounts: [{ kind: "amount", value: discountNum, reasonCode: discountReason }] } : {}),
        ...(approval?.billStatus === "approved" ? { discountApprovalId: approval.approvalId } : {}),
      };
      try {
        setInvoice(await api.post<Invoice>("/billing/otc-checkout", body, { idempotencyKey: keys.current.get("sale", body) }));
        keys.current.done("sale");
        setApproval(null);
        setDraftId(uuidv7());
      } catch (e) {
        // FIN-018: above the owner's threshold the sale waits; ask the owner with the same cart (inbox + push)
        if (!(e instanceof ApiError && e.status === 409 && needsApproval(e.problem))) throw e;
        const req = { invoiceDraftId: draftId, lineItems: body.lineItems, ...(body.discounts ? { discounts: body.discounts } : {}) };
        setApproval(await api.post<DiscountApproval>("/billing/discount-approvals", req, { idempotencyKey: keys.current.get("approval", req) }));
        keys.current.done("approval");
      }
    } catch (e) {
      if (e instanceof ApiError) setAckFor(ackRefusedCode(e.problem));
      setCreateError(e instanceof ApiError ? rxErrorMessage(e.problem) ?? stockErrorMessage(e.problem, e.detail || tv("invoiceFailed")) : errorText(e, ""));
    } finally {
      setCreating(false);
    }
  }

  async function submitPayment(e: React.FormEvent) {
    e.preventDefault();
    setPaymentError(null);
    const amt = Number(amount);
    if (!invoice || !amt || amt <= 0) {
      setPaymentError(tr("validAmount"));
      return;
    }
    setRecording(true);
    try {
      const out = await pay({ invoiceId: invoice.id, method, amountMinor: Math.round(amt * 100), slot: invoice.payments.length });
      if (out.kind === "recorded" || out.kind === "notRecorded") setInvoice(out.invoice as unknown as Invoice);
      if (out.kind === "recorded") setAmount("");
      else if (out.kind === "rejected") setPaymentError(out.message || tv("paymentFailed"));
      else if (out.kind === "unknown") setPaymentError(tv("paymentUnknown"));
      else if (out.kind === "offline") setPaymentError(tv("offline"));
    } finally {
      setRecording(false);
    }
  }

  if (loading) return <main className={styles.page}><div className={styles.state}>{tv("loading")}</div></main>;
  if (forbidden) return <main className={styles.page}><div className={styles.state}>{tv("noAccess")}</div></main>;
  if (error || !context) return <main className={styles.page}><div className={styles.errorState}>{error ?? tv("somethingWrong")}</div></main>;

  const taxName = taxRegime(getIdentity()?.tenantRegion).label; // FEF-040: GST or VAT from the market
  const categories = ["All", ...Array.from(new Set(context.charges.map((c) => c.category)))];
  const visibleCharges = category === "All" ? context.charges : context.charges.filter((c) => c.category === category);

  return (
    <main className={styles.page}>
      <div className={styles.strip}>
        <div className={styles.stripIdentity}>
          <button className={styles.backBtn} onClick={() => router.push("/arrivals")}>{tv("backArrivals")}</button>
          <span className={styles.stripName}>{tr("title")}</span>
          <span className={styles.stripMeta}>{tr("meta")}</span>
        </div>
        <div className={styles.stripIdentity}>
          {invoice && <BillingStatePill state={invoice.status} />}
          {canReturn && <button type="button" className={returnStyles.btn} onClick={() => setReturning(true)}>{tr("customerReturn")}</button>}
        </div>
      </div>
      {returning && <ReturnDialog initialNumber={invoice?.status === "paid" ? invoice.invoiceNumber : undefined} onClose={() => setReturning(false)} />}

      {!invoice && approval && canCheckout && (
        // no 'Pay later' at the counter: there is no visit to come back to
        <ApprovalBanner approval={approval} currency={context.currency} canPin={canApprove} canPayLater={false} reasonLabel={reasons.label}
          onChange={setApproval} onPayLater={() => {}} reload={loadApproval} />
      )}

      {invoice ? (
        <div className={styles.layout} style={{ gridTemplateColumns: "1fr 300px" }}>
          <div className={styles.card}>
            <h2 className={styles.cardTitle}>{invoice.invoiceNumber}</h2>
            <table className={styles.table}>
              <thead><tr><th scope="col">{tv("colCharge")}</th><th scope="col">{tv("colQty")}</th><th scope="col">{tv("colUnitPrice")}</th><th scope="col">{tv("colTaxPct", { tax: taxName })}</th><th scope="col">{tv("colLineTotal")}</th></tr></thead>
              <tbody>
                {invoice.lineItems.map((li) => (
                  <tr key={li.chargeCode}>
                    <td>{li.chargeName}<div className={styles.muted}>{li.category}</div></td>
                    <td>{li.quantity}</td>
                    <td>{formatMoney(li.unitPrice, invoice.currency)}</td>
                    <td>{li.taxRatePercent}</td>
                    <td>{formatMoney(li.lineTotal ?? li.unitPrice * li.quantity, invoice.currency)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            {invoice.payments.length > 0 && (
              <>
                <h2 className={styles.cardTitle} style={{ marginTop: "16px" }}>{tv("payments")}</h2>
                {invoice.payments.map((p) => (
                  <div key={p.id} className={styles.paymentRow}>
                    <span>{methodLabel(p.method, region)}</span>
                    <span>{formatMoney(p.amount, invoice.currency)}</span>
                  </div>
                ))}
              </>
            )}
          </div>

          <div className={styles.card}>
            <div className={styles.totals}>
              <div className={styles.totalsRow}><span>{tv("subtotal")}</span><span>{formatMoney(invoice.subtotal, invoice.currency)}</span></div>
              <div className={styles.totalsRow}><span>{tv("discount")}</span><span>−{formatMoney(invoice.discount, invoice.currency)}</span></div>
              <div className={styles.totalsRow}><span>{tv("taxRow", { tax: taxName })}</span><span>{formatMoney(invoice.tax, invoice.currency)}</span></div>
              <div className={styles.totalsRow}><span>{tv("roundOff")}</span><span>{invoice.roundOff >= 0 ? "+" : "−"}{formatMoney(Math.abs(invoice.roundOff), invoice.currency)}</span></div>
              <div className={styles.totalsRowMain}><span>{tv("total")}</span><span>{formatMoney(invoice.total, invoice.currency)}</span></div>
              <div className={styles.totalsRow}><span>{tv("paid")}</span><span>{formatMoney(invoice.paid, invoice.currency)}</span></div>
              <div className={styles.totalsRow}><span>{tv("balanceDue")}</span><span>{formatMoney(invoice.balanceDue, invoice.currency)}</span></div>
            </div>

            {invoice.status !== "paid" && canPay && (
              <form onSubmit={submitPayment}>
                <h2 className={styles.cardTitle} style={{ marginTop: "16px" }}>{tr("recordPayment")}</h2>
                <div className={styles.paymentMethods}>
                  {PAYMENT_METHODS.map((m) => (
                    <button type="button" key={m} className={method === m ? styles.methodBtnActive : styles.methodBtn} onClick={() => setMethod(m)}>{methodLabel(m, region)}</button>
                  ))}
                </div>
                <input className={styles.discountInput} style={{ width: "100%", marginBottom: "8px" }} type="number" step="0.01"
                  placeholder={tr("amount")} value={amount} onChange={(e) => setAmount(e.target.value)} />
                {paymentError && <div className={styles.errorState}>{paymentError}</div>}
                <PaymentRecoveryBanner phase={payPhase} disabled={recording} onRetry={async (p) => {
                  if (!invoice) return;
                  setRecording(true);
                  try { const o = await pay({ invoiceId: invoice.id, method: p.method, amountMinor: p.amountMinor, slot: invoice.payments.length }); if (o.kind === "recorded") setInvoice(o.invoice as unknown as Invoice); } finally { setRecording(false); }
                }} />
                <button className={styles.recordBtn} type="submit" disabled={recording}>{recording ? tv("recording") : tr("recordPayment")}</button>
              </form>
            )}

            {invoice.status === "paid" && (
              <button className={styles.checkoutBtn} style={{ marginTop: "16px" }} onClick={() => router.push("/checkout/otc")}>
                {tr("newSale")}
              </button>
            )}
          </div>
        </div>
      ) : (
        <div className={styles.layout}>
          <div className={styles.card}>
            <h2 className={styles.cardTitle}>{tv("charges")}</h2>
            <div className={styles.categoryTabs}>
              {categories.map((c) => (
                <button key={c} className={category === c ? styles.catTabActive : styles.catTab} onClick={() => setCategory(c)}>{c === "All" ? tv("all") : c}</button>
              ))}
            </div>
            {visibleCharges.map((c) => {
              const body = (
                <>
                  <span className={styles.chargeName}>{c.name} {c.isRx && <StatusPill tone="danger" icon="alert" label={tv("rx")} />} <StockPill qty={c.stockQty} /></span>
                  <span className={styles.chargePrice}>{formatMoney(c.baseAmount, context.currency)}</span>
                </>
              );
              // PHA-011: a 0-stock item is flagged and not offered (no button at all).
              return c.stockQty != null && c.stockQty <= 0
                ? <div key={c.id} className={styles.chargeItem} style={{ cursor: "default", opacity: 0.7 }}>{body}</div>
                : <button key={c.id} className={styles.chargeItem} onClick={() => addCharge(c)}>{body}</button>;
            })}
          </div>

          <div className={styles.card}>
            <h2 className={styles.cardTitle}>{tv("selectedItems")}</h2>
            {items.length === 0 ? (
              <div className={styles.muted}>{tv("pickHint")}</div>
            ) : (
              <table className={styles.table}>
                <thead><tr><th scope="col">{tv("colCharge")}</th><th scope="col">{tv("colQty")}</th><th scope="col">{tv("colUnitPrice")}</th><th scope="col">{tv("colTax", { tax: taxName })}</th><th scope="col">{tv("colLineTotal")}</th><th scope="col"></th></tr></thead>
                <tbody>
                  {items.map((i) => (
                    <tr key={i.chargeCode}>
                      <td>
                        {i.chargeName}<div className={styles.muted}>{i.category}</div>
                        {links[i.chargeCode] && (
                          <div className={styles.muted} data-testid={`rx-linked-${i.chargeCode}`}>
                            {tr("rxLinked", { drug: links[i.chargeCode].drugName, patient: links[i.chargeCode].patientName, left: links[i.chargeCode].remainingQty })}
                          </div>
                        )}
                        {paperLinks[i.chargeCode] && (
                          <div className={styles.muted} data-testid={`paper-rx-linked-${i.chargeCode}`}>
                            {tr("paperRxLinked", { doctor: paperLinks[i.chargeCode].prescriberName, qty: paperLinks[i.chargeCode].qty })}
                          </div>
                        )}
                        {waitingForRx.includes(i.chargeCode) && linking !== i.chargeCode && paperFor?.code !== i.chargeCode && (
                          <button type="button" className={styles.rxLinkBtn} onClick={() => setLinking(i.chargeCode)}>{tr("linkRx")}</button>
                        )}
                        {/* PHL-020: the paper / photo prescription path; absent without pharmacy:dispense */}
                        {canPaperRx && waitingForRx.includes(i.chargeCode) && paperFor?.code !== i.chargeCode && (
                          <button type="button" className={styles.rxLinkBtn} data-testid={`paper-rx-${i.chargeCode}`}
                            onClick={() => openPaper(i.chargeCode)}>{tr("paperRx")}</button>
                        )}
                        {linking === i.chargeCode && (
                          <RxLinkPicker itemName={i.chargeName} onPick={(l) => link(i.chargeCode, l)} onCancel={() => setLinking(null)} />
                        )}
                        {paperFor?.code === i.chargeCode && (
                          <PaperRxDialog item={{ id: paperFor.itemId, name: i.chargeName }} quantity={i.quantity}
                            onLinked={(p) => linkPaper(i.chargeCode, p)} onCancel={() => setPaperFor(null)} />
                        )}
                        {ackFor === i.chargeCode && (
                          <ScheduleAckDialog itemName={i.chargeName} onCancel={() => setAckFor(null)} onConfirm={(reason) => {
                            setItems((prev) => prev.map((x) => (x.chargeCode === i.chargeCode ? { ...x, scheduleAckReason: reason } : x)));
                            setAckFor(null);
                            setCreateError(null);
                          }} />
                        )}
                      </td>
                      <td>
                        <span className={styles.qtyStepper}>
                          <button type="button" className={styles.stepBtn} onClick={() => setQty(i.chargeCode, i.quantity - 1)}>−</button>
                          {i.quantity}
                          <button type="button" className={styles.stepBtn} onClick={() => setQty(i.chargeCode, i.quantity + 1)}>+</button>
                        </span>
                      </td>
                      <td>{formatMoney(i.unitPrice, context.currency)}</td>
                      <td>{i.taxRatePercent}%</td>
                      <td>{formatMoney(i.unitPrice * i.quantity, context.currency)}</td>
                      <td><button type="button" className={styles.removeBtn} onClick={() => setQty(i.chargeCode, 0)}>{tv("remove")}</button></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>

          <div className={styles.card}>
            <div className={styles.totals}>
              <div className={styles.totalsRow}><span>{tv("subtotal")}</span><span>{money(subtotal)}</span></div>
              {canDiscount && (
                <div className={styles.totalsRow}>
                  <span>{tv("discount")}</span>
                  <input className={styles.discountInput} type="number" step="0.01" min="0" value={discount} onChange={(e) => setDiscount(e.target.value)} />
                </div>
              )}
              {canDiscount && discountNum > 0 && (
                <div className={styles.totalsRow}>
                  <span>{tv("discountReason")}</span>
                  <select aria-label={tv("discountReason")} className={styles.discountInput} value={discountReason} onChange={(e) => setDiscountReason(e.target.value)}>
                    <option value="">{reasons.error ? tr("reasonsFailed") : tv("reasonPlaceholder")}</option>
                    {reasons.items.map((r) => <option key={r.code} value={r.code}>{r.label}</option>)}
                  </select>
                </div>
              )}
              <div className={styles.totalsRow}><span>{tv("taxRow", { tax: taxName })}</span><span>{money(tax)}</span></div>
              <div className={styles.totalsRow}><span>{tv("roundOff")}</span><span>{roundOff >= 0 ? "+" : "−"}{money(Math.abs(roundOff))}</span></div>
              <div className={styles.totalsRowMain}><span>{tv("total")}</span><span>{money(previewTotal)}</span></div>
            </div>
            {qs.loading && <p className={styles.muted} role="status">{tv("quoteLoading")}</p>}
            {qs.error && <div className={styles.errorState} role="alert" data-testid="quote-error">{qs.error}</div>}
            {qs.quote?.documentType === "bill_of_supply" && <p className={styles.muted} data-testid="bill-of-supply-note">{tv("billOfSupplyNote")}</p>}
            <p className={styles.muted}>{tr("noRecord")}</p>
            {waitingForRx.length > 0 && (
              <div className={styles.errorState} data-testid="rx-wait">{tr("rxWait")}</div>
            )}
            {createError && <div className={styles.errorState} role="alert">{createError}</div>}
            {canCheckout && (
              <button className={styles.checkoutBtn} onClick={submitCheckout} disabled={creating || items.length === 0 || waitingForRx.length > 0 || qs.loading || !!qs.error}>
                {creating ? tr("generating") : tv("checkout")}
              </button>
            )}
          </div>
        </div>
      )}
    </main>
  );
}
