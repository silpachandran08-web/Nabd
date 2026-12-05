"use client";

import { Suspense, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import styles from "./solo.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError } from "../../lib/api";
import { dropKey, keyFor } from "../../lib/idempotency";
import { can } from "../../lib/permissions";
import { useHasMounted } from "../../lib/useHasMounted";
import { useVisitSummary } from "./useVisitSummary";

type Result = { invoiceId?: string; paymentUrl?: string; qrPayload?: string; linkExpiresAt?: string; status?: string; paid?: boolean; rxShared?: boolean; receiptShared?: boolean; followUpSet?: boolean; warnings?: string[] };
const FOLLOW_UP_DAYS = [0, 7, 14, 30] as const;
const WARNING: Record<string, string> = {
  follow_up_failed: "The follow-up reminder was not set.",
  payment_failed: "The payment was not recorded. Take it from Billing.",
  payment_link_failed: "The payment link could not be made. Take payment from Billing.",
  rx_not_signed: "The prescription is not signed yet, so it was not sent.",
  rx_share_failed: "The prescription was not sent. Send it again from the consult.",
  receipt_after_payment: "The receipt will be sent once the payment is received.",
  receipt_share_failed: "The receipt was not sent.",
};

// CLN-010 solo.done: one screen, one tap. The visit must already be signed and handed to checkout (the consult's close step).
export default function SoloDone() {
  return <Suspense fallback={null}><SoloDoneInner /></Suspense>;
}

function SoloDoneInner() {
  const router = useRouter();
  const entry = useSearchParams().get("entry");
  const mounted = useHasMounted();
  const q = useVisitSummary(entry);
  const [days, setDays] = useState<number>(0);
  const [method, setMethod] = useState<"cash" | "upi_link">("cash");
  const [rx, setRx] = useState(true);
  const [receipt, setReceipt] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<Result | null>(null);

  const canPay = mounted && can("billing:edit");
  const canShare = mounted && can("patients:edit");
  const status = q.data?.patient?.queueStatus;

  async function submit() {
    if (!entry || busy) return;
    setBusy(true); setError(null);
    const scope = `solo.complete.${entry}`;
    const body = {
      ...(days > 0 ? { followUp: { inDays: days, reason: "follow_up" } } : {}),
      payment: { method }, share: { rx: canShare && rx, receipt: canShare && receipt },
    };
    try {
      setResult(await api.post<Result>(`/visits/${entry}/complete`, body, { idempotencyKey: keyFor(scope) }));
      dropKey(scope);
    } catch (e) {
      setError(e instanceof ApiError && e.status === 409 && e.detail ? e.detail : e instanceof ApiError ? (e.detail ?? "Couldn't close the visit. Try again.") : "Couldn't reach the server. Check your connection and try again.");
    } finally { setBusy(false); }
  }

  if (!entry) return <main className={styles.page}><EmptyState icon="users" title="No visit selected." hint="Open a patient from Today." /></main>;
  if (q.error) return <main className={styles.page}><ErrorState message="Couldn't load the visit. Try again." onRetry={() => void q.refetch()} /></main>;
  if (!q.data) return <main className={styles.page}><Skeleton rows={4} label="Loading the visit" /></main>;

  if (result) {
    return (
      <main className={styles.page}>
        <h1 className={styles.title}>Visit closed</h1>
        <section className={styles.card} aria-live="polite">
          <p className={styles.line}><span>Payment</span><b>{result.paid ? "Received" : result.paymentUrl ? "Waiting for the patient" : "Open on the bill"}</b></p>
          {result.paymentUrl && <p className={styles.line}><span>Pay link</span><a href={result.paymentUrl} target="_blank" rel="noreferrer">Open</a></p>}
          {result.qrPayload && <p className={styles.muted}>UPI: {result.qrPayload}</p>}
          <p className={styles.line}><span>Prescription sent</span><b>{result.rxShared ? "Yes" : "No"}</b></p>
          <p className={styles.line}><span>Receipt sent</span><b>{result.receiptShared ? "Yes" : "No"}</b></p>
          <p className={styles.line}><span>Follow-up set</span><b>{result.followUpSet ? "Yes" : "No"}</b></p>
        </section>
        {(result.warnings ?? []).map((w) => <div key={w} className={styles.notice} role="alert">{WARNING[w] ?? "A step did not finish."}</div>)}
        <button type="button" className={`${styles.barBtn} ${styles.barPrimary}`} onClick={() => router.push("/solo")}>Back to Today</button>
      </main>
    );
  }

  if (status !== "checkout_pending") {
    return (
      <main className={styles.page}>
        <EmptyState icon="users" title="Sign the note and send to checkout first." hint="Then come back here to take payment and share." />
        {mounted && can("clinical:edit") && <button type="button" className={`${styles.barBtn} ${styles.barPrimary}`} onClick={() => router.push(`/consult?entry=${encodeURIComponent(entry)}&step=close`)}>Sign and send to checkout</button>}
      </main>
    );
  }

  return (
    <main className={styles.page}>
      <h1 className={styles.title}>Close visit</h1>
      <p className={styles.subtitle}>{q.data.patient?.name}</p>
      <section className={styles.card}>
        <h2 className={styles.cardTitle}>Follow-up</h2>
        <div className={styles.chips} role="radiogroup" aria-label="Follow-up">
          {FOLLOW_UP_DAYS.map((d) => <button key={d} type="button" role="radio" aria-checked={days === d} className={`${styles.barBtn} ${days === d ? styles.barPrimary : ""}`} onClick={() => setDays(d)}>{d === 0 ? "None" : `${d} days`}</button>)}
        </div>
      </section>
      {canPay && (
        <section className={styles.card}>
          <h2 className={styles.cardTitle}>Payment</h2>
          <div className={styles.chips} role="radiogroup" aria-label="Payment method">
            <button type="button" role="radio" aria-checked={method === "cash"} className={`${styles.barBtn} ${method === "cash" ? styles.barPrimary : ""}`} onClick={() => setMethod("cash")}>Cash received</button>
            <button type="button" role="radio" aria-checked={method === "upi_link"} className={`${styles.barBtn} ${method === "upi_link" ? styles.barPrimary : ""}`} onClick={() => setMethod("upi_link")}>UPI link</button>
          </div>
        </section>
      )}
      {canShare && (
        <section className={styles.card}>
          <h2 className={styles.cardTitle}>Share on WhatsApp</h2>
          <label className={styles.line}><span>Prescription</span><input type="checkbox" checked={rx} onChange={(e) => setRx(e.target.checked)} /></label>
          <label className={styles.line}><span>Receipt</span><input type="checkbox" checked={receipt} onChange={(e) => setReceipt(e.target.checked)} /></label>
        </section>
      )}
      {error && <div className={styles.notice} role="alert">{error}</div>}
      <nav className={styles.bar} aria-label="Close visit">
        {canPay && <button type="button" className={`${styles.barBtn} ${styles.barPrimary}`} disabled={busy} onClick={() => void submit()}>{busy ? "Closing…" : "Close visit"}</button>}
      </nav>
    </main>
  );
}
