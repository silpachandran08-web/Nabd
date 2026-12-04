"use client";

import { useEffect, useRef, useState } from "react";
import { formatMoney } from "@nabd/domain";
import { useTranslations } from "next-intl";
import Dialog from "../ui/Dialog";
import { ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText, intentKeys } from "../../lib/api";
import { usePriceReasons } from "../checkout/priceReasons";
import { usePaymentMethodLabel } from "../../lib/paymentMethodText";
import { getIdentity } from "../../lib/session";
import styles from "../checkout/pharmacyReturn.module.css";
import tableStyles from "../../(clinic)/checkout/checkout.module.css";
import { refundBody, refundErrorKey, type Basis, type RefundInvoice } from "./refundRequest";

// FIN-013: the cashier's refund drawer. Lines or a goodwill amount, a coded reason, optionally one payment to hand the money back to.
// It raises a pending request; a second person (billing:approve) decides it in RefundApprovals. The caller renders it only for billing:edit.
export default function RefundDrawer({ invoiceId, onClose, onSent }: { invoiceId: string; onClose: () => void; onSent?: () => void }) {
  const t = useTranslations("billing.refundDrawer");
  const methodLabel = usePaymentMethodLabel();
  const region = getIdentity()?.tenantRegion;
  const reasons = usePriceReasons();
  const [inv, setInv] = useState<RefundInvoice | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [basis, setBasis] = useState<Basis>("lines");
  const [picks, setPicks] = useState<Record<string, string>>({});
  const [amount, setAmount] = useState("");
  const [reasonCode, setReasonCode] = useState("");
  const [note, setNote] = useState("");
  const [paymentId, setPaymentId] = useState("");
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const keys = useRef(intentKeys());

  const load = () => {
    setLoadError(null);
    setInv(null);
    api.get<RefundInvoice>(`/billing/invoices/${encodeURIComponent(invoiceId)}`).then(setInv, (e) => setLoadError(errorText(e, t("loadFailed"))));
  };
  useEffect(() => { void Promise.resolve().then(load); /* eslint-disable-next-line react-hooks/exhaustive-deps */ }, [invoiceId]);

  async function send() {
    if (!inv) return;
    setError(null);
    const r = refundBody(inv, { basis, picks, amount, reasonCode, note, paymentId, needsNote: reasons.items.find((x) => x.code === reasonCode)?.requiresNote ?? false });
    if ("problem" in r) { setError(t(`problem.${r.problem}`, { name: r.name ?? "" })); return; }
    setSending(true);
    try {
      await api.post(`/billing/invoices/${encodeURIComponent(invoiceId)}/refund-requests`, r.body, { idempotencyKey: keys.current.get("refund", r.body) });
      keys.current.done("refund");
      setDone(true);
      onSent?.();
    } catch (e) {
      const k = e instanceof ApiError ? refundErrorKey(e.problem) : null;
      setError(k ? t(`error.${k}`) : errorText(e, t("sendFailed")));
    } finally { setSending(false); }
  }

  return (
    <Dialog title={t("title")} onClose={onClose} size="drawer">
      {loadError ? <ErrorState message={loadError} onRetry={load} />
        : !inv ? <Skeleton rows={4} label={t("loading")} />
        : done ? <div className={styles.notice} role="status">{t("sent")}</div>
        : (
          <form onSubmit={(e) => { e.preventDefault(); void send(); }}>
            <p className={tableStyles.muted}>{t("invoice", { number: inv.invoiceNumber, paid: formatMoney(Number(inv.paid), inv.currency) })}</p>
            <div role="radiogroup" aria-label={t("basis")} className={styles.find}>
              {(["lines", "amount"] as const).map((b) => (
                <label key={b} className={styles.check}>
                  <input type="radio" name="basis" checked={basis === b} onChange={() => setBasis(b)} /> {t(`basis_${b}`)}
                </label>
              ))}
            </div>
            {basis === "lines" ? (
              inv.lineItems.length === 0 ? <p className={tableStyles.muted}>{t("noLines")}</p> : (
                <table className={tableStyles.table}>
                  <thead><tr><th scope="col">{t("colRefund")}</th><th scope="col">{t("colItem")}</th><th scope="col">{t("colQty")}</th></tr></thead>
                  <tbody>
                    {inv.lineItems.map((l) => {
                      const q = picks[l.id];
                      return (
                        <tr key={l.id}>
                          <td><input type="checkbox" aria-label={t("refundItem", { name: l.chargeName })} checked={q !== undefined}
                            onChange={(e) => setPicks((p) => { const n = { ...p }; if (e.target.checked) n[l.id] = "1"; else delete n[l.id]; return n; })} /></td>
                          <td>{l.chargeName}<div className={tableStyles.muted}>{formatMoney(Number(l.lineTotal), inv.currency)}</div></td>
                          <td>{q !== undefined && <input className={styles.qty} type="number" min={1} max={l.quantity} aria-label={t("qtyOf", { name: l.chargeName })} value={q}
                            onChange={(e) => setPicks((p) => ({ ...p, [l.id]: e.target.value }))} />} <span className={tableStyles.muted}>/ {l.quantity}</span></td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              )
            ) : (
              <>
                <label className={tableStyles.muted} htmlFor="rf-amount">{t("amount")}</label>
                <input id="rf-amount" className={styles.input} inputMode="decimal" value={amount} onChange={(e) => setAmount(e.target.value)} />
                {inv.payments.length > 1 && (
                  <select className={styles.input} aria-label={t("refundTo")} value={paymentId} onChange={(e) => setPaymentId(e.target.value)}>
                    <option value="">{t("asPaid")}</option>
                    {inv.payments.map((p) => <option key={p.id} value={p.id}>{methodLabel(p.method, region)} · {formatMoney(Number(p.amount), inv.currency)}</option>)}
                  </select>
                )}
              </>
            )}
            <label className={tableStyles.muted} htmlFor="rf-reason">{t("reason")}</label>
            {reasons.loading ? <Skeleton rows={1} label={t("loading")} /> : reasons.error ? <div className={tableStyles.errorState} role="alert">{t("reasonsFailed")}</div> : (
              <select id="rf-reason" className={styles.input} value={reasonCode} onChange={(e) => setReasonCode(e.target.value)}>
                <option value="">{t("pickReason")}</option>
                {reasons.items.map((r) => <option key={r.code} value={r.code}>{r.label}</option>)}
              </select>
            )}
            <label className={tableStyles.muted} htmlFor="rf-note">{t("note")}</label>
            <textarea id="rf-note" className={styles.input} maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} />
            {error && <div className={tableStyles.errorState} role="alert">{error}</div>}
            <div className={styles.actions}>
              <button type="submit" className={styles.primary} disabled={sending}>{sending ? t("sending") : t("send")}</button>
            </div>
          </form>
        )}
    </Dialog>
  );
}
