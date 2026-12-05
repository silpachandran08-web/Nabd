"use client";

// CLN-051 (dentist "lab work due back"): GET /v1/specialty/dental/lab-work (open lab work, clinic-wide); overdue rows first.
import { useTranslations } from "next-intl";
import { EmptyState } from "../../ui/StateViews";
import { clinicToday, formatClinicDate } from "../../../lib/clinicTime";
import { labBucket, sortLab, type LabItem } from "../../../lib/dentalPlans";
import WidgetCard from "./WidgetCard";
import { useWidgetData } from "./useWidgetData";
import styles from "../myDay.module.css";

const SHOWN = 6;

export default function LabDueBackWidget() {
  const t = useTranslations("shell.specialty.myDay");
  const data = useWidgetData<{ items: LabItem[] }>("labDueBack", "/specialty/dental/lab-work");
  return (
    <WidgetCard id="labDueBack" title={t("labDueBack")} hint={t("labDueBackHint")} data={data} count={(d) => d.items?.length ?? 0}>
      {(d) => {
        const rows = sortLab(d.items ?? []);
        const today = clinicToday();
        return rows.length === 0 ? <EmptyState icon="calendar" title={t("labDueBackEmpty")} /> : (
          <ul className={styles.list}>
            {rows.slice(0, SHOWN).map((r) => (
              <li key={r.stageId} className={styles.drow}>
                <span className={styles.qmain}><span className={styles.qname}>{r.patientName ?? t("patient")}</span><span className={styles.hint}>{r.stageName}{r.labPartner ? ` · ${r.labPartner}` : ""}</span></span>
                {r.dueBackOn && <span className={styles.time}>{labBucket(r, today) === "overdue" ? t("overdue", { date: formatClinicDate(r.dueBackOn, { day: "numeric", month: "short" }) }) : t("due", { date: formatClinicDate(r.dueBackOn, { day: "numeric", month: "short" }) })}</span>}
              </li>
            ))}
            {rows.length > SHOWN && <li className={styles.more}>{t("moreCount", { n: rows.length - SHOWN })}</li>}
          </ul>
        );
      }}
    </WidgetCard>
  );
}
