"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { formatMoney } from "@nabd/i18n/format";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, reasonText, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import styles from "../../(clinic)/setup/setup.module.css";
import { draftProblem, REWARD_TYPES, rowStatusKey, toDraft, toRequest, type Draft, type ReferralRewardsPage, type ReferralSettings } from "./referralProgram";

// COM-059 (owner.growth, Referral rewards tab): the programme settings and the referrer table. Everyone with setup:view reads; the form exists only with setup:edit.
// Rewards are clinic credit only: the type list has no cash entry. KSA clinics see the advertising-permit note and the programme starts off.
export default function ReferralRewardsPanel() {
  const t = useTranslations("shell.referral");
  const canEdit = can("setup:edit");
  const [settings, setSettings] = useState<ReferralSettings | null>(null);
  const [page, setPage] = useState<ReferralRewardsPage | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try {
      const [s, p] = await Promise.all([api.get<ReferralSettings>("/setup/referral-program"), api.get<ReferralRewardsPage>("/setup/referral-program/rewards?limit=50")]);
      setSettings(s); setPage(p);
    } catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  if (error) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><ErrorState message={error} onRetry={() => void load()} /></div>;
  if (settings === null || page === null) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><Skeleton rows={4} label={t("loading")} /></div>;

  const d = draft ?? toDraft(settings);
  const problem = draftProblem(d, settings);
  const edit = (patch: Partial<Draft>) => { setDraft({ ...d, ...patch }); setMsg(null); };
  const money = (minor: number) => formatMoney(minor, settings.currency, { minor: true });

  async function save() {
    if (!settings || problem || busy) return;
    setBusy(true); setMsg(null);
    try {
      const r = await api.put<ReferralSettings>("/setup/referral-program", toRequest(d, settings));
      setSettings(r); setDraft(null); setMsg(t("saved"));
    } catch (e) { setMsg(reasonText(e, t("saveFailed"))); }
    finally { setBusy(false); }
  }

  return (
    <div className={styles.card} data-testid="referral-rewards">
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {settings.advertisingPermitRequired && <div className={styles.hint} role="note" data-testid="referral-ksa-note">{t("ksaNote")}</div>}
      {!canEdit ? (
        <dl data-testid="referral-view">
          <dt>{t("programme")}</dt><dd>{settings.enabled ? t("on") : t("off")}</dd>
          {settings.rewardType && <><dt>{t("rewardType")}</dt><dd>{t(`type.${settings.rewardType}`)}{settings.amountMinor != null ? `: ${money(settings.amountMinor)}` : settings.addonChargeCode ? `: ${settings.addonChargeCode}` : ""}</dd></>}
          <dt>{t("cap")}</dt><dd>{settings.monthlyCap}</dd>
          <dt>{t("expiry")}</dt><dd>{settings.expiryDays}</dd>
        </dl>
      ) : (
        <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
          <label className={styles.label}><input type="checkbox" checked={d.enabled} onChange={(e) => edit({ enabled: e.target.checked })} /> {t("enable")}</label>
          <div className={styles.row}>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="ref-type">{t("rewardType")}</label>
              <select id="ref-type" className={styles.select} value={d.type} onChange={(e) => edit({ type: e.target.value as Draft["type"] })}>
                <option value="">{t("choose")}</option>
                {REWARD_TYPES.filter((x) => settings.rewardTypes.includes(x)).map((x) => <option key={x} value={x}>{t(`type.${x}`)}</option>)}
              </select>
            </div>
            {d.type === "addon" ? (
              <div className={styles.field}>
                <label className={styles.label} htmlFor="ref-addon">{t("addon")}</label>
                <input id="ref-addon" className={styles.input} value={d.addon} maxLength={40} onChange={(e) => edit({ addon: e.target.value })} />
              </div>
            ) : (
              <div className={styles.field}>
                <label className={styles.label} htmlFor="ref-amount">{t("amount", { currency: settings.currency })}</label>
                <input id="ref-amount" className={styles.input} inputMode="decimal" value={d.amount} onChange={(e) => edit({ amount: e.target.value })} />
              </div>
            )}
            <div className={styles.field}>
              <label className={styles.label} htmlFor="ref-cap">{t("cap")}</label>
              <input id="ref-cap" className={styles.input} type="number" min={1} max={50} value={d.cap} onChange={(e) => edit({ cap: e.target.value })} />
            </div>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="ref-expiry">{t("expiry")}</label>
              <input id="ref-expiry" className={styles.input} type="number" min={1} max={365} value={d.expiry} onChange={(e) => edit({ expiry: e.target.value })} />
            </div>
          </div>
          {settings.advertisingPermitRequired && settings.advertisingPermitAcknowledgedAt == null && (
            <label className={styles.label}><input type="checkbox" checked={d.permit} onChange={(e) => edit({ permit: e.target.checked })} /> {t("permitConfirm")}</label>
          )}
          {problem && <div role="alert" className={styles.hint}>{t(`problem.${problem}`)}</div>}
          <div className={styles.actions}>
            <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || problem !== null}>{t("save")}</button>
          </div>
        </form>
      )}
      {msg && <div role="status" className={styles.hint}>{msg}</div>}
      <h3 className={styles.cardTitle}>{t("table")}</h3>
      {page.items.length === 0 ? <EmptyState title={t("none")} /> : (
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead><tr><th scope="col">{t("col.referrer")}</th><th scope="col">{t("col.code")}</th><th scope="col">{t("col.status")}</th><th scope="col">{t("col.date")}</th></tr></thead>
            <tbody>
              {page.items.map((r) => (
                <tr key={r.attributionId}>
                  <td>{r.referrerName ?? t("unknown")}</td><td>{r.code}</td>
                  <td><span className={`${styles.pill} ${r.status === "rewarded" ? styles.pillDone : r.status === "capped" ? styles.pillSkipped : styles.pillPending}`}>{t(`status.${rowStatusKey(r)}`)}</span></td>
                  <td>{new Date(r.createdAt).toLocaleDateString()}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
