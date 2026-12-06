"use client";

// CLN-051 (dentist "pending plans"): GET /v1/specialty/dental/plans?status=active, clinic-wide; shows plans with open stages.
import { useTranslations } from "next-intl";
import { EmptyState } from "../../ui/StateViews";
import { pendingPlans, nextStage, progress, type DentalPlan } from "../../../lib/dentalPlans";
import WidgetCard from "./WidgetCard";
import { useWidgetData } from "./useWidgetData";
import styles from "../myDay.module.css";

const SHOWN = 6;

export default function PendingPlansWidget() {
  const t = useTranslations("shell.specialty.myDay");
  const data = useWidgetData<{ items: DentalPlan[] }>("pendingPlans", "/specialty/dental/plans?status=active");
  return (
    <WidgetCard id="pendingPlans" title={t("pendingPlans")} hint={t("pendingPlansHint")} data={data} count={(d) => pendingPlans(d.items ?? []).length}>
      {(d) => {
        const rows = pendingPlans(d.items ?? []);
        return rows.length === 0 ? <EmptyState icon="calendar" title={t("pendingPlansEmpty")} /> : (
          <ul className={styles.list}>
            {rows.slice(0, SHOWN).map((p) => {
              const pr = progress(p);
              return (
                <li key={p.id} className={styles.drow}>
                  <span className={styles.qmain}><span className={styles.qname}>{t(`planKind.${p.kind}`)}</span><span className={styles.hint}>{nextStage(p)?.name}</span></span>
                  <span className={styles.time}>{t("planProgress", { done: pr.done, total: pr.total })}</span>
                </li>
              );
            })}
            {rows.length > SHOWN && <li className={styles.more}>{t("moreCount", { n: rows.length - SHOWN })}</li>}
          </ul>
        );
      }}
    </WidgetCard>
  );
}
