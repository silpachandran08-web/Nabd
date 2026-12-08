"use client";
// ADM-034 owner.plan: the plans on offer side by side (price, seats, branches, visits, modules), read from the public catalogue
// in the clinic's currency. Read-only, so there are no restricted controls; changing plan stays in PlanAccountPanel.
import { useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import { formatMoney } from "@nabd/i18n/format";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { getter, key } from "../../lib/query";
import { comparisonPlans, moduleRows, type CatalogueEntry } from "./planComparison";
import type { PlanSummary } from "./planAccount";
import styles from "./planComparison.module.css";

export default function PlanComparison() {
  const t = useTranslations("billing.planCompare");
  const tm = useTranslations("billing.plan");
  // Same key and fetch as PlanAccountPanel, so this adds no request; only the clinic's currency is read from it.
  const sumQ = useQuery({ queryKey: key("plan-summary"), queryFn: getter<PlanSummary>("/setup/subscription") });
  const catQ = useQuery({ queryKey: key("plan-catalogue"), queryFn: getter<CatalogueEntry[]>("/plans/catalogue") });

  if (catQ.isPending) return <Skeleton rows={4} label={t("loading")} />;
  if (catQ.isError) return <ErrorState message={t("loadFailed")} onRetry={() => void catQ.refetch()} />;
  const plans = comparisonPlans(catQ.data, sumQ.data?.currency ?? null);
  if (plans.length === 0) return <EmptyState icon="info" title={t("empty")} />;
  const current = sumQ.data?.planCode ?? null;
  const rows = moduleRows(plans);
  const modName = (m: string) => (tm.has(`module.${m}`) ? tm(`module.${m}`) : m);
  const limit = (n: number | null) => (n === null ? t("noLimit") : String(n));

  return (
    <section className={styles.panel} aria-labelledby="plan-compare-h">
      <h2 id="plan-compare-h" className={styles.h2}>{t("title")}</h2>
      <div className={styles.scroll} tabIndex={0} role="region" aria-labelledby="plan-compare-h">
        <table className={styles.table}>
          <thead>
            <tr>
              <th scope="col">{t("feature")}</th>
              {plans.map((p) => (
                <th key={p.code} scope="col" data-current={p.code === current || undefined}>
                  {p.name}{p.code === current && <span className={styles.badge}>{tm("current")}</span>}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            <tr>
              <th scope="row">{t("price")}</th>
              {plans.map((p) => <td key={p.code}>{tm("perMonth", { amount: formatMoney(p.priceMinor, p.currency, { minor: true }) })} <span className={styles.muted}>{t(`basis.${p.pricingBasis === "per_doctor" ? "perDoctor" : "perClinic"}`)}</span></td>)}
            </tr>
            <tr><th scope="row">{t("seats")}</th>{plans.map((p) => <td key={p.code}>{limit(p.seats)}</td>)}</tr>
            <tr><th scope="row">{t("branches")}</th>{plans.map((p) => <td key={p.code}>{limit(p.branches)}</td>)}</tr>
            <tr><th scope="row">{t("visits")}</th>{plans.map((p) => <td key={p.code}>{limit(p.visitsPerMonth)}</td>)}</tr>
            {rows.map((m) => (
              <tr key={m}>
                <th scope="row">{modName(m)}</th>
                {plans.map((p) => <td key={p.code}>{p.modules.has(m) ? <span aria-label={t("included")}>✓</span> : <span aria-label={t("notIncluded")}>—</span>}</td>)}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
