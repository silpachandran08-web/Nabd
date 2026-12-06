"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { can } from "../../../lib/permissions";
import styles from "./offline.module.css";
import OfflineCheckInDialog from "./OfflineCheckInDialog";
import ReconciliationPanel from "./ReconciliationPanel";
import type { useOfflineDesk } from "./useOfflineDesk";

type Desk = ReturnType<typeof useOfflineDesk>;

/** ACC-034: shown only to a desk that can check in. Online and idle it renders nothing. */
export default function OfflineDeskBar({ desk }: { desk: Desk }) {
  const t = useTranslations("arrivals.offline");
  const [open, setOpen] = useState(false);
  if (!desk.enabled || !can("queue:create")) return null;
  const show = desk.offline || desk.pending > 0 || desk.outcomes.length > 0 || desk.unreadable;
  if (!show) return null;
  return (
    <section className={styles.wrap} aria-label={t("region")}>
      {desk.unreadable && <div className={styles.warn} role="alert">{t("unreadable")}</div>}
      {desk.offline && (
        <div className={styles.warn} role="status">
          <strong>{t("offlineTitle")}</strong> {t("offlineBody")}
          {desk.ready && !desk.unreadable && <button type="button" className={styles.btn} onClick={() => setOpen(true)}>{t("checkIn")}</button>}
        </div>
      )}
      {desk.pending > 0 && (
        <div className={styles.info} role="status">
          {desk.syncing ? t("syncing", { count: desk.pending }) : t("pending", { count: desk.pending })}
          {desk.syncError && !desk.syncing && <> {t("retrying")} <button type="button" className={styles.link} onClick={() => void desk.flush()}>{t("retryNow")}</button></>}
        </div>
      )}
      <ReconciliationPanel outcomes={desk.outcomes} onDismiss={desk.dismiss} />
      {open && <OfflineCheckInDialog desk={desk} onClose={() => setOpen(false)} />}
    </section>
  );
}
