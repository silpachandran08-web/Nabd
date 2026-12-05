"use client";
// COM-056 owner settings: the Google review link, delay and cap. Everyone is asked equally by default; the filtered mode sits behind a
// toggle that shows the risk text and needs a confirmation (the server refuses it otherwise: 422 RISK_NOT_ACKNOWLEDGED). The form is
// absent for anyone without setup:edit (they see the saved values).
import { useState } from "react";
import { useTranslations } from "next-intl";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ErrorState, Skeleton } from "../../components/ui/StateViews";
import { api, reasonText } from "../../lib/api";
import { getter, key } from "../../lib/query";
import { can } from "../../lib/permissions";
import { useHasMounted } from "../../lib/useHasMounted";
import { invalidReason, toBody, type ReviewSettings } from "./reviewSettings";
import styles from "./messagingSettings.module.css";

type Draft = { url: string; delay: number; cap: number; gating: boolean; riskConfirmed: boolean };
const toDraft = (s: ReviewSettings): Draft => ({ url: s.googleReviewUrl ?? "", delay: s.delayMinutes, cap: s.capMonths, gating: s.gating.enabled, riskConfirmed: s.gating.enabled });

export default function ReviewSettingsCard() {
  const t = useTranslations("common.reviewSettings");
  const qc = useQueryClient();
  const mounted = useHasMounted();
  const canEdit = mounted && can("setup:edit");
  const q = useQuery({ queryKey: key("review-settings"), queryFn: getter<ReviewSettings>("/setup/review-settings") });
  const [draft, setDraft] = useState<Draft | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);

  if (q.isPending) return <Skeleton rows={3} label={t("loading")} />;
  if (q.isError) return <ErrorState message={t("loadFailed")} onRetry={() => void q.refetch()} />;
  const d = draft ?? toDraft(q.data);
  const problem = invalidReason(d);
  const edit = (patch: Partial<Draft>) => { setDraft({ ...d, ...patch }); setSaved(false); };

  async function save() {
    if (problem || busy) return;
    setBusy(true);
    setError(null);
    try {
      const r = await api.put<ReviewSettings>("/setup/review-settings", toBody(d, new Date()));
      qc.setQueryData(key("review-settings"), r);
      setDraft(null);
      setSaved(true);
    } catch (e) {
      setError(reasonText(e, t("saveFailed")));
    } finally {
      setBusy(false);
    }
  }

  const s = q.data;
  return (
    <section className={styles.card} aria-labelledby="review-settings-h" data-testid="review-settings">
      <h2 id="review-settings-h" className={styles.h3}>{t("title")}</h2>
      <p className={styles.muted}>{t("lead")}</p>
      {saved && <div className={styles.notice} role="status">{t("saved")}</div>}
      {!canEdit ? (
        <dl className={styles.dl} data-testid="review-settings-view">
          <dt>{t("link")}</dt>
          <dd>{s.googleReviewUrl ?? t("notSet")}</dd>
          <dt>{t("delay")}</dt>
          <dd>{s.delayMinutes}</dd>
          <dt>{t("cap")}</dt>
          <dd>{s.capMonths}</dd>
          <dt>{t("everyone")}</dt>
          <dd>{s.gating.enabled ? t("gatingOn") : t("gatingOff")}</dd>
        </dl>
      ) : (
        <>
          <label className={styles.field}>
            <span>{t("link")}</span>
            <input className={styles.input} type="url" inputMode="url" value={d.url} onChange={(e) => edit({ url: e.target.value })} aria-describedby="review-link-hint" />
          </label>
          <p id="review-link-hint" className={styles.muted}>{t("linkHint")}</p>
          <label className={styles.field}>
            <span>{t("delay")}</span>
            <input className={styles.input} type="number" min={0} max={10080} value={d.delay} onChange={(e) => edit({ delay: Number(e.target.value) })} />
          </label>
          <label className={styles.field}>
            <span>{t("cap")}</span>
            <input className={styles.input} type="number" min={1} max={24} value={d.cap} onChange={(e) => edit({ cap: Number(e.target.value) })} />
          </label>
          <p className={styles.muted}>{d.gating ? t("gatingOn") : t("everyone")}</p>
          <label className={styles.check}>
            <input type="checkbox" checked={d.gating} onChange={(e) => edit({ gating: e.target.checked, riskConfirmed: false })} /> {t("gatingLabel")}
          </label>
          {d.gating && (
            <fieldset className={styles.fieldset} data-testid="review-risk">
              <legend className={styles.legend}>{t("riskTitle")}</legend>
              <p className={styles.muted}>{t("riskText")}</p>
              <label className={styles.check}>
                <input type="checkbox" checked={d.riskConfirmed} onChange={(e) => edit({ riskConfirmed: e.target.checked })} /> {t("riskConfirm")}
              </label>
            </fieldset>
          )}
          {problem && <div className={styles.error} role="alert">{t(`invalid.${problem}`)}</div>}
          {error && <div className={styles.error} role="alert">{error}</div>}
          <div className={styles.actions}>
            <button type="button" className={styles.btn} disabled={!!problem || busy} onClick={() => void save()}>{busy ? t("saving") : t("save")}</button>
          </div>
        </>
      )}
    </section>
  );
}
