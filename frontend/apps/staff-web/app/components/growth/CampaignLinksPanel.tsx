"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, reasonText, errorText } from "../../lib/api";
import styles from "../../(clinic)/setup/setup.module.css";
import { CHANNELS, draftProblem, emptyDraft, toRequest, type CampaignLink, type Draft } from "./campaignLinks";

// ADM-053 (owner.growth, Attribution tab): tagged click-to-WhatsApp links. Rendered only with setup:edit (the page gates it), so there is no read-only variant.
// The link holds a tag and nothing about a patient; bookings and revenue per tag are in Reports > Sources.
export default function CampaignLinksPanel() {
  const t = useTranslations("shell.campaignLinks");
  const [links, setLinks] = useState<CampaignLink[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft>(emptyDraft);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const key = useRef<string | null>(null); // one Idempotency-Key per attempt, kept until it succeeds so a retry cannot create twice

  const load = useCallback(async () => {
    setError(null);
    try { setLinks(await api.get<CampaignLink[]>("/growth/links")); } catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  if (error) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><ErrorState message={error} onRetry={() => void load()} /></div>;
  if (links === null) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><Skeleton rows={3} label={t("loading")} /></div>;

  const problem = draftProblem(draft);
  const edit = (patch: Partial<Draft>) => { setDraft({ ...draft, ...patch }); setMsg(null); key.current = null; };

  async function create() {
    if (problem || busy) return;
    setBusy(true); setMsg(null);
    key.current ??= crypto.randomUUID();
    try {
      const l = await api.post<CampaignLink>("/growth/links", toRequest(draft), { idempotencyKey: key.current });
      setLinks([l, ...(links ?? [])]); setDraft(emptyDraft); key.current = null; setMsg(t("created"));
    } catch (e) { setMsg(reasonText(e, t("createFailed"))); }
    finally { setBusy(false); }
  }
  async function copy(url: string) {
    try { await navigator.clipboard.writeText(url); setMsg(t("copied")); } catch { setMsg(t("copyFailed")); }
  }

  return (
    <div className={styles.card} data-testid="campaign-links">
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      <form onSubmit={(e) => { e.preventDefault(); void create(); }}>
        <div className={styles.row}>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="cl-channel">{t("channel")}</label>
            <select id="cl-channel" className={styles.select} value={draft.channel} onChange={(e) => edit({ channel: e.target.value as Draft["channel"] })}>
              <option value="">{t("choose")}</option>
              {CHANNELS.map((c) => <option key={c} value={c}>{t(`channels.${c}`)}</option>)}
            </select>
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="cl-tag">{t("tag")}</label>
            <input id="cl-tag" className={styles.input} value={draft.tag} maxLength={24} onChange={(e) => edit({ tag: e.target.value })} />
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="cl-promo">{t("promo")}</label>
            <input id="cl-promo" className={styles.input} value={draft.promo} maxLength={20} onChange={(e) => edit({ promo: e.target.value })} />
          </div>
        </div>
        {problem && (draft.tag !== "" || draft.promo !== "") && <div className={styles.hint} role="note">{t(`problem.${problem}`)}</div>}
        <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || problem !== null}>{t("create")}</button>
      </form>
      {msg && <div className={styles.hint} role="status">{msg}</div>}
      {links.length === 0 ? <EmptyState title={t("empty")} hint={t("emptyHint")} /> : (
        <div style={{ overflowX: "auto" }}>
          <table className={styles.table}>
            <thead><tr><th scope="col">{t("tag")}</th><th scope="col">{t("channel")}</th><th scope="col">{t("promo")}</th><th scope="col">{t("link")}</th></tr></thead>
            <tbody>
              {links.map((l) => (
                <tr key={l.id}>
                  <td>{l.tag}</td><td>{t(`channels.${l.channel}`)}</td><td>{l.promoCode ?? "—"}</td>
                  <td><button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => void copy(l.url)}>{t("copy")}</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
