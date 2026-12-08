"use client";

import { moneyFormatter } from "@nabd/i18n";
import { useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import styles from "./billing.module.css";
import { getter, key } from "../../lib/query";
import {
  exceptionLines, hasGatewayActivity, linesUrl, minorToMajor, needsAttention, netTies, settlementsUrl, UNSETTLED_URL,
  type GatewayDayClose, type SettlementItem, type SettlementLine, type UnsettledPayment,
} from "./settlementModel";

/** FIN-022: gateway money apart from cash on the day-close screen: collected vs settled, the day's payouts and the exceptions to act on.
 * The parent renders it only for the Owner side (reports:view + billing:approve); nothing here changes money. */
export default function GatewaySettlement({ day, currency, gateway }: { day: string; currency: string; gateway: GatewayDayClose }) {
  const t = useTranslations("billing.dayClose.gateway");
  const money = moneyFormatter(currency);
  const m = (minor: number) => money.format(minorToMajor(minor));
  const payoutsQ = useQuery({ queryKey: key("settlements", { day }), queryFn: getter<{ items: SettlementItem[] }>(settlementsUrl(day)), enabled: gateway.settlements > 0 });
  const unsettledQ = useQuery({ queryKey: key("settlements-unsettled", { day }), queryFn: getter<{ items: UnsettledPayment[]; total: number; graceDays: number }>(UNSETTLED_URL), enabled: gateway.unsettled > 0 });
  const [open, setOpen] = useState<string | null>(null);
  return (
    <section className={styles.card} aria-label={t("title")}>
      <div className={styles.cardHead}>
        {t("title")}
        {hasGatewayActivity(gateway) && <span className={needsAttention(gateway) ? styles.pillWarn : styles.pillOk}>{needsAttention(gateway) ? t("needsAttention") : t("allMatched")}</span>}
      </div>
      {!hasGatewayActivity(gateway) ? <div className={styles.line}><span className={styles.lineSub}>{t("none")}</span></div> : (
        <>
          <div className={styles.line}><span>{t("collected")}<div className={styles.lineSub}>{t("payments", { count: gateway.collectedCount })}</div></span><span className={styles.amtOk}>{m(gateway.collectedMinor)}</span></div>
          {gateway.refundedMinor > 0 && <div className={styles.line}><span>{t("refunded")}</span><span className={styles.amtMuted}>{m(gateway.refundedMinor)}</span></div>}
          <div className={styles.line}><span>{t("settled")}<div className={styles.lineSub}>{t("payouts", { count: gateway.settlements })}</div></span><span className={styles.amt}>{m(gateway.settledNetMinor)}</span></div>
          <div className={styles.line}><span>{t("exceptions")}</span><span className={gateway.exceptions ? styles.amtBad : styles.amtOk}>{gateway.exceptions}</span></div>
          <div className={styles.line}><span>{t("unsettled", { days: unsettledQ.data?.graceDays ?? 3 })}</span><span className={gateway.unsettled ? styles.amtBad : styles.amtOk}>{gateway.unsettled}</span></div>
        </>
      )}
      {payoutsQ.isError && <div className={styles.error} role="alert">{t("loadFailed")}</div>}
      {payoutsQ.isLoading && <div className={styles.line}><span className={styles.lineSub}>{t("loading")}</span></div>}
      {payoutsQ.data?.items.map((p) => (
        <div key={p.settlementId}>
          <div className={styles.line}>
            <span>{p.provider}<div className={styles.lineSub}>{t("breakdown", { gross: m(p.grossMinor), fees: m(p.feesMinor), tax: m(p.taxOnFeesMinor) })}{!netTies(p) && ` · ${t("notTied")}`}</div></span>
            <span className={styles.amt}>{m(p.netMinor)}</span>
          </div>
          {p.exceptions > 0 && <button type="button" className={styles.btnSmall} style={{ minHeight: 44 }} aria-expanded={open === p.settlementId} onClick={() => setOpen(open === p.settlementId ? null : p.settlementId)}>{t("review", { count: p.exceptions })}</button>}
          {open === p.settlementId && <Lines id={p.settlementId} m={m} />}
        </div>
      ))}
      {unsettledQ.isError && <div className={styles.error} role="alert">{t("loadFailed")}</div>}
      {unsettledQ.data?.items.map((u) => (
        <div key={u.paymentId} className={styles.line}>
          <span>{t("unsettledRow", { ref: u.gatewayRef })}<div className={styles.lineSub}>{new Date(u.recordedAt).toLocaleDateString("en-GB")}</div></span>
          <span className={styles.amtBad}>{m(u.amountMinor)}</span>
        </div>
      ))}
    </section>
  );
}

function Lines({ id, m }: { id: string; m: (minor: number) => string }) {
  const t = useTranslations("billing.dayClose.gateway");
  const q = useQuery({ queryKey: key("settlement-lines", { id }), queryFn: getter<{ items: SettlementLine[] }>(linesUrl(id)) });
  if (q.isError) return <div className={styles.error} role="alert">{t("loadFailed")}</div>;
  if (q.isLoading || !q.data) return <div className={styles.line}><span className={styles.lineSub}>{t("loading")}</span></div>;
  const rows = exceptionLines(q.data.items);
  if (rows.length === 0) return <div className={styles.line}><span className={styles.lineSub}>{t("noExceptions")}</span></div>;
  return (
    <ol className={styles.history}>
      {rows.map((l) => (
        <li key={l.lineId} className={styles.line} data-status={l.matchStatus}>
          <span>{l.gatewayRef}<div className={styles.lineSub}>{t(`status.${l.matchStatus}`)}{l.nabdAmountMinor !== null && ` · ${t("nabdHas", { amount: m(l.nabdAmountMinor) })}`}</div></span>
          <span className={l.matchStatus === "mismatch" ? styles.amtWarn : styles.amtBad}>{m(l.amountMinor)}</span>
        </li>
      ))}
    </ol>
  );
}
