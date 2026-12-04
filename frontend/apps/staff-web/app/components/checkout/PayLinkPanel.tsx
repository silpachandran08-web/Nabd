"use client";

// FIN-020: pay by UPI QR or by a payment link sent on WhatsApp. Absent without billing:edit, without a connected gateway (FIN-019) and on a paid or
// void invoice; the desk then keeps recording payments by hand. The invoice turns paid by the gateway webhook; this panel only watches the intent.
import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { formatMoney } from "@nabd/domain";
import styles from "../../(clinic)/checkout/checkout.module.css";
import { api, ApiError, reasonText } from "../../lib/api";
import { can } from "../../lib/permissions";
import { isFinal, normaliseStatus, POLL_MS, showPayPanel, upiHref, type IntentStatus } from "./payLinkModel";

type Created = { intentId: string; url?: string; qrPayload?: string; expiresAt: string };

export default function PayLinkPanel({ invoiceId, invoiceStatus, balance, currency, onPaid }: {
  invoiceId: string; invoiceStatus: string; balance: number; currency: string; onPaid: () => void;
}) {
  const tr = useTranslations("checkout.payLink");
  const canEdit = can("billing:edit");
  const [connected, setConnected] = useState(false);
  const [busy, setBusy] = useState<"qr" | "link" | null>(null);
  const [intent, setIntent] = useState<(Created & { kind: "qr" | "link" }) | null>(null);
  const [status, setStatus] = useState<IntentStatus>("created");
  const [error, setError] = useState<string | null>(null);
  const key = useRef<{ kind: string; id: string } | null>(null); // one Idempotency-Key per user tap, reused on a retry of the same tap
  const onPaidRef = useRef(onPaid);
  useEffect(() => { onPaidRef.current = onPaid; }, [onPaid]);

  useEffect(() => { // a failed read only hides the panel: payments stay recordable by hand
    if (!canEdit) return;
    let live = true;
    api.get<{ connected: boolean }>("/billing/gateway-accounts/current").then((c) => { if (live) setConnected(c.connected); }).catch(() => {});
    return () => { live = false; };
  }, [canEdit]);

  const intentId = intent?.intentId;
  useEffect(() => {
    if (!intentId || isFinal(status)) return;
    const t = setInterval(async () => {
      try {
        const s = normaliseStatus((await api.get<{ status?: string }>(`/billing/payment-intents/${intentId}`)).status);
        if (s !== "created") { setStatus(s); if (s === "paid") onPaidRef.current(); }
      } catch { /* keep waiting: the next tick or the server-side poller settles it */ }
    }, POLL_MS);
    return () => clearInterval(t);
  }, [intentId, status]);

  const start = useCallback(async (kind: "qr" | "link") => {
    setError(null); setBusy(kind);
    if (!key.current || key.current.kind !== kind) key.current = { kind, id: crypto.randomUUID() };
    try {
      const r = await api.post<Created>(`/billing/invoices/${invoiceId}/payment-intents`, { kind, recipient: "patient" }, { idempotencyKey: key.current.id });
      setIntent({ ...r, kind }); setStatus("created"); key.current = null;
    } catch (e) {
      if (e instanceof ApiError && e.status === 409 && /GATEWAY_NOT_CONNECTED/.test(JSON.stringify(e.problem ?? ""))) setConnected(false);
      else setError(reasonText(e, tr("failed")));
    }
    setBusy(null);
  }, [invoiceId, tr]);

  if (!showPayPanel({ connected, canEdit, invoiceStatus, balance })) return null;
  const href = upiHref(intent?.qrPayload);
  return (
    <section aria-label={tr("title")} style={{ marginBlockStart: "12px" }}>
      <h3 className={styles.cardTitle}>{tr("title")}</h3>
      <div style={{ display: "flex", gap: "8px", flexWrap: "wrap" }}>
        <button type="button" className={styles.backBtn} style={{ minBlockSize: 44 }} disabled={busy !== null} onClick={() => void start("qr")}>
          {busy === "qr" ? tr("creating") : tr("qr")}
        </button>
        <button type="button" className={styles.backBtn} style={{ minBlockSize: 44 }} disabled={busy !== null} onClick={() => void start("link")}>
          {busy === "link" ? tr("creating") : tr("sendLink")}
        </button>
      </div>
      {error && <div className={styles.errorState} role="alert">{error}</div>}
      {intent && (
        <div role="status" aria-live="polite" className={styles.muted} style={{ marginBlockStart: "8px" }}>
          {status === "created" && <p>{tr(intent.kind === "qr" ? "waitingQr" : "waitingLink", { amount: formatMoney(balance, currency) })}</p>}
          {status === "created" && intent.kind === "qr" && href && <p><a href={href}>{tr("openUpi")}</a></p>}
          {status === "paid" && <p>{tr("paid")}</p>}
          {status === "failed" && <p>{tr("declined")}</p>}
          {status === "expired" && <p>{tr("expired")}</p>}
        </div>
      )}
    </section>
  );
}
