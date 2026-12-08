"use client";
// PLT-057: banner above the support ticket form. Says what support may see, only after the owner approves, for how long, and that
// every step is in the audit log. Anyone who may open the owner's Compliance screen also sees the requests open right now.
import { useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import styles from "./account.module.css";
import { can } from "../../lib/permissions";
import { getter, key } from "../../lib/query";
import { useHasMounted } from "../../lib/useHasMounted";
import { openRequests, scopeKey, SCOPE_KEYS, type AccessRequest } from "./supportAccessScope";

export default function SupportAccessNotice() {
  const t = useTranslations("common.supportTicket.access");
  const mounted = useHasMounted();
  const mayList = mounted && can("compliance:view");
  const q = useQuery({
    queryKey: key("support-access-requests"), enabled: mayList,
    queryFn: getter<{ items: AccessRequest[] }>("/support-access/requests"),
  });
  const open = openRequests(q.data?.items);

  return (
    <div className={styles.card} role="note" aria-label={t("title")} data-testid="support-access-notice">
      <strong>{t("title")}</strong>
      <p className={styles.muted}>{t("lead")}</p>
      <ul className={styles.muted}>
        {SCOPE_KEYS.map((s) => <li key={s}>{t(`scope.${s}`)}</li>)}
      </ul>
      {mayList && q.isError && <p className={styles.muted} role="status">{t("loadFailed")}</p>}
      {mayList && q.isSuccess && (open.length === 0
        ? <p className={styles.muted}>{t("none")}</p>
        : <ul>{open.map((r) => <li key={r.id}>{t("open", { status: t(`status.${r.status}`), scope: t(`scope.${scopeKey(r.scope)}`), minutes: r.minutes })}</li>)}</ul>)}
    </div>
  );
}
