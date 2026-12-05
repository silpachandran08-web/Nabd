"use client";

// ACC-051: the owner's find-a-doctor listing switch (default off). Rendered only for setup:edit; the API still allows the owner alone.
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "../../(clinic)/setup/setup.module.css";
import { ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, reasonText } from "../../lib/api";
import { flip, listingView, type Listing } from "../../lib/aggregatorListing";

export default function AggregatorListingCard() {
  const t = useTranslations("queue.bookingPage.listing");
  const [data, setData] = useState<Listing | null>(null);
  const [error, setError] = useState(false);
  const [fail, setFail] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    try { setData(await api.get<Listing>("/aggregator/listing")); setError(false); } catch { setError(true); }
  }, []);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  if (error && !data) return <div className={styles.card}><ErrorState message={t("loadError")} onRetry={() => void load()} /></div>;
  if (!data) return <div className={styles.card}><Skeleton rows={2} label={t("loading")} /></div>;

  const view = listingView(data);
  async function change() {
    if (!data) return;
    setBusy(true); setFail(null);
    try { setData(await api.put<Listing>("/aggregator/listing", flip(data))); } catch (e) {
      setFail(e instanceof ApiError && e.status === 403 ? t("ownerOnly") : reasonText(e, t("saveError")));
    } finally { setBusy(false); }
  }

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("help")}</p>
      <span className={view.state === "on" ? styles.pillActive : styles.pillInactive}>{t(view.state)}</span>
      <p className={styles.hint}>{t("effective")}</p>
      {view.changedAt && <p className={styles.hint}>{t("changedAt", { when: new Date(view.changedAt).toLocaleString() })}</p>}
      {fail && <div className={styles.errorState} role="alert">{fail}</div>}
      <button type="button" className={styles.btnPrimary} disabled={busy} onClick={() => void change()}>{t(view.action)}</button>
    </div>
  );
}
