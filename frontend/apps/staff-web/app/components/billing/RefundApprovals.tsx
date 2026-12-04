"use client";

import { useCallback, useEffect, useState } from "react";
import { formatMoney } from "@nabd/domain";
import { useTranslations } from "next-intl";
import type { RefundRequestPage, RefundRequestResponse } from "@nabd/api-client/generated";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText, intentKeys } from "../../lib/api";
import { can } from "../../lib/permissions";
import { useRef } from "react";
import { usePriceReasons } from "../checkout/priceReasons";
import styles from "../checkout/pharmacyReturn.module.css";
import tableStyles from "../../(clinic)/checkout/checkout.module.css";
import { refundErrorKey } from "./refundRequest";

// FIN-013 approvals inbox: every pending refund request. Absent without billing:approve + billing:view (the grants of the approve and list endpoints).
// The server enforces maker-checker (SAME_USER) and the owner threshold; a refused decision shows its reason, nothing is hidden by guessing.
export default function RefundApprovals() {
  const allowed = can("billing:approve") && can("billing:view");
  const t = useTranslations("billing.refundApprovals");
  const td = useTranslations("billing.refundDrawer");
  const reasons = usePriceReasons();
  const [items, setItems] = useState<RefundRequestResponse[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [actError, setActError] = useState<string | null>(null);
  const [rejecting, setRejecting] = useState<string | null>(null);
  const [why, setWhy] = useState("");
  const keys = useRef(intentKeys());

  const load = useCallback(async () => {
    setError(null);
    try { setItems((await api.get<RefundRequestPage>("/billing/refund-requests?status=pending")).items ?? []); }
    catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [t]);
  useEffect(() => { if (allowed) void Promise.resolve().then(load); }, [allowed, load]);
  if (!allowed) return null;

  async function decide(r: RefundRequestResponse, approve: boolean) {
    setBusy(r.id ?? null); setActError(null); setNotice(null);
    const body = approve ? { expectedAmount: r.amount } : { reason: why.trim() };
    const verb = approve ? "approve" : "reject";
    try {
      const ok = await api.post<{ creditNoteNumber?: string }>(`/billing/refund-requests/${r.id}/${verb}`, body, { idempotencyKey: keys.current.get(`${verb}-${r.id}`, body) });
      keys.current.done(`${verb}-${r.id}`);
      setNotice(approve ? t("approved", { number: ok.creditNoteNumber ?? "" }) : t("rejected", { number: r.invoiceNumber ?? "" }));
      setRejecting(null); setWhy("");
      await load();
    } catch (e) {
      const k = e instanceof ApiError ? refundErrorKey(e.problem) : null;
      setActError(k ? td(`error.${k}`) : errorText(e, t("decideFailed")));
      if (k === "changed" || k === "decided") await load();
    } finally { setBusy(null); }
  }

  return (
    <section className={styles.section} aria-label={t("title")}>
      <h3 className={tableStyles.cardTitle}>{t("title")}</h3>
      {notice && <div className={styles.notice} role="status">{notice}</div>}
      {actError && <div className={tableStyles.errorState} role="alert">{actError}</div>}
      {error ? <ErrorState message={error} onRetry={() => void load()} />
        : items === null ? <Skeleton rows={3} label={t("loading")} />
        : items.length === 0 ? <EmptyState title={t("none")} icon="check" />
        : items.map((r) => (
          <div key={r.id} className={styles.pending}>
            <span>
              {r.invoiceNumber} · {formatMoney(r.amount ?? 0, r.currency ?? "")}
              <span className={tableStyles.muted}>{t("by", { name: r.requestedByName ?? t("unknown"), reason: reasons.label(r.reasonCode) })}</span>
              {r.note && <span className={tableStyles.muted}> · {r.note}</span>}
            </span>
            {rejecting === r.id ? (
              <span className={styles.rowActions}>
                <input className={styles.input} aria-label={t("rejectReason")} maxLength={500} value={why} onChange={(e) => setWhy(e.target.value)} />
                <button type="button" className={styles.primary} disabled={busy !== null || !why.trim()} onClick={() => void decide(r, false)}>{t("confirmReject")}</button>
                <button type="button" className={styles.btn} onClick={() => { setRejecting(null); setWhy(""); }}>{t("cancel")}</button>
              </span>
            ) : (
              <span className={styles.rowActions}>
                <button type="button" className={styles.primary} disabled={busy !== null} onClick={() => void decide(r, true)}>{t("approve")}</button>
                <button type="button" className={styles.btn} disabled={busy !== null} onClick={() => setRejecting(r.id ?? null)}>{t("reject")}</button>
              </span>
            )}
          </div>
        ))}
    </section>
  );
}
