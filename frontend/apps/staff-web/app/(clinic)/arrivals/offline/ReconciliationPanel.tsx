"use client";

import { useTranslations } from "next-intl";
import styles from "./offline.module.css";
import type { Outcome } from "./offlineLogic";

/** Provisional token -> real token, plus what the server declined and why. Nothing is dropped without a line here. */
export default function ReconciliationPanel({ outcomes, onDismiss }: { outcomes: Outcome[]; onDismiss: () => void }) {
  const t = useTranslations("arrivals.offline");
  if (outcomes.length === 0) return null;
  return (
    <div className={styles.panel} role="status" aria-label={t("reconTitle")}>
      <div className={styles.panelHead}>
        <strong>{t("reconTitle")}</strong>
        <button type="button" className={styles.link} onClick={onDismiss}>{t("dismiss")}</button>
      </div>
      <ul className={styles.list}>
        {outcomes.map((o) => (
          <li key={o.opId} className={o.outcome === "rejected" ? styles.bad : o.outcome === "duplicate" ? styles.dup : styles.ok}>
            <span>{o.label || t("unnamed")}</span>
            <span>
              {o.outcome === "applied" && t("applied", { provisional: o.provisionalToken ?? "", token: o.realToken ?? "" })}
              {o.outcome === "duplicate" && t("duplicate", { token: o.realToken ?? "" })}
              {o.outcome === "rejected" && t("rejected", { reason: t.has(`reason.${o.error}`) ? t(`reason.${o.error}`) : (o.error ?? "") })}
            </span>
          </li>
        ))}
      </ul>
    </div>
  );
}
