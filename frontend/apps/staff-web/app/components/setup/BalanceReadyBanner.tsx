"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { api, ApiError } from "../../lib/api";
import { usePermissions } from "../../lib/usePermissions";
import { addResults, chunks, entryIds, type NotifyResult, type OpenBalancePage } from "./balanceLogic";
import styles from "./worklist.module.css";

/** PHL-015: after a goods receipt, "Balances waiting: N" for the items just received, and (pharmacy:dispense) a button that sends each
 * patient the "ready for pickup" message. The server skips patients who opted out and never messages the same fill twice. */
export default function BalanceReadyBanner({ itemIds, count }: { itemIds: string[]; count: number }) {
  const t = useTranslations("checkout.balances");
  const { can } = usePermissions();
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState<NotifyResult | null>(null);
  const [failed, setFailed] = useState(false);
  if (count <= 0) return null;

  async function notify() {
    setBusy(true);
    setFailed(false);
    try {
      const pages: OpenBalancePage[] = [];
      for (const id of itemIds) {
        let cursor: string | null | undefined;
        do {
          const p = await api.get<OpenBalancePage>(`/pharmacy/open-balances?itemId=${id}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`);
          pages.push(p);
          cursor = p.nextCursor;
        } while (cursor);
      }
      const results: NotifyResult[] = [];
      for (const worklistEntryIds of chunks(entryIds(pages))) results.push(await api.post<NotifyResult>("/pharmacy/open-balances/notify", { worklistEntryIds }));
      setDone(addResults(results));
    } catch (e) {
      setFailed(!(e instanceof ApiError && e.status === 401));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className={styles.notice} role="status" data-testid="grn-balances">
      <strong>{t("waiting", { count })}</strong>
      {can("pharmacy:dispense") && !done && (
        <button type="button" className={styles.primary} disabled={busy} onClick={() => void notify()}>{busy ? t("sending") : t("notify")}</button>
      )}
      {done && <span> {t("sent", { accepted: done.accepted, skipped: done.skipped })}</span>}
      {failed && <span role="alert"> {t("failed")}</span>}
    </div>
  );
}
