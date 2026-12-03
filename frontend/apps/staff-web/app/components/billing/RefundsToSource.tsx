"use client";

// FIN-021 (billing.invoices): approved refunds go back to the payment they came from. Each refund-to payment shows a status
// chip (processing until the gateway's webhook, then refunded or failed with the gateway's reason). "Refund to source", "Retry"
// and "Paid in cash" need billing:approve and are absent without it (the server checks it too).
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { moneyFormatter } from "@nabd/i18n";
import styles from "../../(clinic)/setup/setup.module.css";
import StatusPill, { type PillTone } from "../ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, intentKeys, reasonText } from "../../lib/api";
import { can } from "../../lib/permissions";
import { sourceView, type RefundSources, type SourceChip } from "../../lib/refundToSource";

type Request = { id: string; invoiceNumber?: string | null; amount: number | string; currency: string; reasonCode?: string | null; createdAt?: string };
type Page = { items: Request[]; nextCursor?: string | null };

const intents = intentKeys();
const TONE: Record<SourceChip, PillTone> = { processing: "sync", refunded: "ok", failed: "danger", toRefund: "warn" };

export default function RefundsToSource() {
  const t = useTranslations("billing.refundSource");
  const [items, setItems] = useState<Request[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const r = await api.get<Page>("/billing/refund-requests?status=approved&limit=50");
      setItems(r.items); setError(null);
    } catch (e) { setError(reasonText(e, t("loadFailed"))); }
  }, [t]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  return (
    <section className={styles.card} aria-labelledby="refund-source-title">
      <h2 id="refund-source-title" className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.subtitle}>{t("subtitle")}</p>
      {error && !items ? <ErrorState message={error} onRetry={() => void load()} />
        : !items ? <Skeleton rows={3} label={t("loading")} />
        : items.length === 0 ? <EmptyState title={t("empty")} />
        : items.map((r) => <RequestRow key={r.id} req={r} />)}
    </section>
  );
}

function RequestRow({ req }: { req: Request }) {
  const t = useTranslations("billing.refundSource");
  const [s, setS] = useState<RefundSources | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const approve = can("billing:approve");
  const money = moneyFormatter(req.currency);

  const load = useCallback(async () => {
    try { setS(await api.get<RefundSources>(`/billing/refund-requests/${req.id}/sources`)); setError(null); }
    catch (e) { setError(reasonText(e, t("sourcesFailed"))); }
  }, [req.id, t]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  async function act(kind: "gateway" | "cash", paymentId: string, amount: number | string) {
    const name = `refund-${kind}-${req.id}-${paymentId}`;
    const body = { paymentId, amount };
    setBusy(paymentId); setError(null);
    try {
      await api.post(kind === "gateway" ? `/billing/refund-requests/${req.id}/gateway-refund` : `/billing/refund-requests/${req.id}/cash-refund`,
        body, { idempotencyKey: intents.get(name, body) });
      intents.done(name); // a retry after a failure is a new attempt, so it gets a new key
      await load();
    } catch (e) { setError(reasonText(e, t("actionFailed"))); } finally { setBusy(null); }
  }

  return (
    <div className={styles.card}>
      <h3 className={styles.cardTitle}>{t("requestTitle", { number: req.invoiceNumber ?? "", amount: money.format(req.amount) })}</h3>
      {error && <div className={styles.errorState} role="alert">{error}</div>}
      {!s ? (error ? null : <Skeleton rows={1} label={t("loading")} />) : s.sources.length === 0 ? <p className={styles.hint}>{t("noSources")}</p> : (
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead><tr><th scope="col">{t("method")}</th><th scope="col">{t("remaining")}</th><th scope="col">{t("status")}</th><th scope="col">{t("actions")}</th></tr></thead>
            <tbody>
              {s.sources.map((src) => {
                const v = sourceView(src, approve);
                return (
                  <tr key={src.paymentId}>
                    <td>{src.method}</td>
                    <td>{money.format(src.remaining)}</td>
                    <td>
                      <StatusPill tone={TONE[v.chip]} label={t(`chip.${v.chip}`)} />
                      {v.failureReason && <div className={styles.hint}>{t("failedBecause", { reason: v.failureReason })}</div>}
                    </td>
                    <td>
                      {v.toSource && (
                        <button type="button" className={styles.btnPrimary} disabled={busy !== null} onClick={() => void act("gateway", src.paymentId, src.remaining)}>
                          {v.chip === "failed" ? t("retry") : t("refundToSource")}
                        </button>
                      )}
                      {v.cash && (v.chip === "failed" || !src.gateway) && (
                        <button type="button" className={styles.btn} disabled={busy !== null} onClick={() => void act("cash", src.paymentId, src.remaining)}>
                          {t("paidInCash")}
                        </button>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
