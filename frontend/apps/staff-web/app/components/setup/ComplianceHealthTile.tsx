"use client";

import Link from "next/link";
import { useTranslations } from "next-intl";
import StatusPill from "../ui/StatusPill";
import { ErrorState, Skeleton } from "../ui/StateViews";
import styles from "../../(clinic)/overview/overview.module.css";
import { tally, TONE, worst } from "./complianceHealth";
import { useComplianceHealth } from "./ComplianceHealthCard";

// ADM-033: the overview's summary tile: the worst light, the counts, and a link to the card. Mounted only with compliance:view.
export default function ComplianceHealthTile() {
  const t = useTranslations("shell.complianceHealth");
  const { card, error, load } = useComplianceHealth();
  return (
    <section className={styles.card} aria-label={t("title")} aria-busy={card === null && error === null} data-testid="compliance-health-tile">
      <div className={styles.cardLabel}>{t("title")}</div>
      {error !== null ? <ErrorState message={error || t("loadFailed")} onRetry={() => void load()} />
        : card === null ? <Skeleton rows={2} label={t("loading")} />
        : (() => {
          const n = tally(card.lights);
          const w = worst(card.lights);
          return (
            <>
              <div><StatusPill tone={TONE[w]} label={t(`status.${w}`)} /></div>
              <p className={styles.alertSub}>{t("tally", { red: n.red, amber: n.amber, green: n.green, unknown: n.unknown })}</p>
              <Link className={styles.inlineLink} href="/setup/compliance">{t("open")}</Link>
            </>
          );
        })()}
    </section>
  );
}
