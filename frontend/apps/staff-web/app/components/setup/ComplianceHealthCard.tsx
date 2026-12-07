"use client";

import { useCallback, useEffect, useState } from "react";
import Link from "next/link";
import { useTranslations } from "next-intl";
import StatusPill from "../ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import styles from "../../(clinic)/setup/setup.module.css";
import { safeFix, sortLights, tally, TONE, worst, type Card } from "./complianceHealth";

/** One fetch for the card and the overview tile (the server caches the answer for 5 minutes per clinic). */
export function useComplianceHealth() {
  const [card, setCard] = useState<Card | null>(null);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(async () => {
    setError(null);
    try { setCard(await api.get<Card>("/setup/compliance-health")); } catch (e) { setError(errorText(e, "")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);
  return { card, error, load };
}

// ADM-033 (owner.setup, Compliance health tab): nine lights in a 3x3 grid, each with plain words and a link to the fix. A light the server could not
// compute shows grey 'unknown'; the others still render. Needs compliance:view (the page gates it).
export default function ComplianceHealthCard() {
  const t = useTranslations("shell.complianceHealth");
  const { card, error, load } = useComplianceHealth();
  if (error !== null) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><ErrorState message={error || t("loadFailed")} onRetry={() => void load()} /></div>;
  if (card === null) return <div className={styles.card}><h2 className={styles.cardTitle}>{t("title")}</h2><Skeleton rows={3} label={t("loading")} /></div>;
  const lights = sortLights(card.lights);
  const n = tally(lights);
  return (
    <div className={styles.card} data-testid="compliance-health">
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {lights.length === 0 ? <EmptyState title={t("empty")} hint={t("emptyHint")} /> : (
        <>
          <p className={styles.hint} role="status" data-testid="compliance-tally">{t("tally", { red: n.red, amber: n.amber, green: n.green, unknown: n.unknown })}</p>
          <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))", gap: "var(--nb-space-12)" }}>
            {lights.map((l) => {
              const href = safeFix(l.fixUrl);
              return (
                <section key={l.code} aria-label={t(`codes.${l.code}`)} data-testid={`light-${l.code}`} data-status={l.status}
                  style={{ border: "1px solid var(--nb-border-subtle)", borderRadius: "var(--nb-radius-lg)", padding: "var(--nb-space-16)", display: "grid", gap: "var(--nb-space-8)", alignContent: "start" }}>
                  <div style={{ fontWeight: 600 }}>{t(`codes.${l.code}`)}</div>
                  <div><StatusPill tone={TONE[l.status]} label={t(`status.${l.status}`)} /></div>
                  <div style={{ fontSize: 13, color: "var(--nb-text-secondary)" }}>{l.summary}</div>
                  {href && <Link href={href} className={styles.btn} style={{ minBlockSize: 44, display: "inline-flex", alignItems: "center", justifyContent: "center" }}>{l.status === "green" ? t("view") : t("fix")}</Link>}
                </section>
              );
            })}
          </div>
          <p className={styles.hint} data-testid="compliance-worst">{t("worst", { status: t(`status.${worst(lights)}`) })}</p>
        </>
      )}
    </div>
  );
}
