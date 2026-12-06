"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { checkStatus, pendingFor, recordPayment, type PayOutcome } from "../../lib/idempotency";
import { payFetcher } from "../../lib/payFetcher";
import styles from "../../(clinic)/checkout/checkout.module.css";

// FEF-008: a payment whose answer never arrived shows "Checking payment status…", then "Payment recorded" or
// "Not recorded — retry" (retry re-sends the same Idempotency-Key). After a reload the pending intent is checked
// automatically. The cashier never has to guess whether the money landed.
type Phase = { kind: "idle" } | { kind: "checking" } | { kind: "recorded" } | { kind: "notRecorded"; method: string; amountMinor: number; message?: string };
type Inv = { id: string; payments: unknown[] };

export function usePaymentRecovery(invoice: Inv | null | undefined, onInvoice: (inv: never) => void) {
  const [phase, setPhase] = useState<Phase>({ kind: "idle" });
  const invoiceId = invoice?.id;

  useEffect(() => { // reload mid-timeout: restore the intent and its key, then ask the server
    if (!invoiceId) return;
    const [p] = pendingFor(invoiceId);
    if (!p) return;
    let live = true;
    void Promise.resolve().then(async () => {
      if (!live) return;
      setPhase({ kind: "checking" });
      const out = await checkStatus(payFetcher, invoiceId, p.key, p.scope);
      if (!live) return;
      if (out.kind === "recorded") { onInvoice(out.invoice as never); setPhase({ kind: "recorded" }); }
      else if (out.kind === "notRecorded") setPhase({ kind: "notRecorded", method: p.method, amountMinor: p.amountMinor });
      else setPhase({ kind: "idle" });
    });
    return () => { live = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- once per invoice
  }, [invoiceId]);

  const pay = useCallback(async (p: { invoiceId: string; method: string; amountMinor: number; slot: number }): Promise<PayOutcome> => {
    let checked = false;
    setPhase({ kind: "idle" });
    const out = await recordPayment(payFetcher, p, () => { checked = true; setPhase({ kind: "checking" }); });
    if (out.kind === "notRecorded") setPhase({ kind: "notRecorded", method: p.method, amountMinor: p.amountMinor, message: out.message });
    else setPhase(out.kind === "recorded" && checked ? { kind: "recorded" } : { kind: "idle" });
    return out;
  }, []);

  return { phase, pay };
}

export function PaymentRecoveryBanner({ phase, onRetry, disabled }: { phase: Phase; onRetry: (p: { method: string; amountMinor: number }) => void; disabled?: boolean }) {
  const t = useTranslations("checkout.payRecovery");
  if (phase.kind === "idle") return null;
  if (phase.kind === "checking") return <div className={styles.state} role="status">{t("checking")}</div>;
  if (phase.kind === "recorded") return <div className={styles.state} role="status">{t("recorded")}</div>;
  return (
    <div className={styles.errorState} role="alert">
      {t("notRecorded")}
      <button type="button" className={styles.recordBtn} disabled={disabled} onClick={() => onRetry(phase)}>{t("retry")}</button>
    </div>
  );
}
