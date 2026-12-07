"use client";

// CLN-015: /results is the doctor's inbox. A clinic with the lab module keeps the PHL-049 lab-report list (PDFs, release to the patient) one tab over.
import { useState } from "react";
import { useTranslations } from "next-intl";
import ResultsInbox from "../../components/results/ResultsInbox";
import LabReportInbox from "../../components/lab/LabReportInbox";
import styles from "../../components/results/results.module.css";
import { can } from "../../lib/permissions";

export default function ResultsHome() {
  const t = useTranslations("shell.results");
  const [tab, setTab] = useState<"inbox" | "reports">("inbox");
  const showReports = can("lab:view");
  return (
    <>
      {showReports && (
        <div className={styles.tabs} role="tablist" aria-label={t("title")}>
          {(["inbox", "reports"] as const).map((v) => (
            <button key={v} type="button" role="tab" aria-selected={tab === v} className={tab === v ? styles.tabOn : styles.tab} onClick={() => setTab(v)}>
              {v === "inbox" ? t("tabInbox") : t("tabReports")}
            </button>
          ))}
        </div>
      )}
      {tab === "inbox" || !showReports ? <ResultsInbox /> : <LabReportInbox />}
    </>
  );
}
