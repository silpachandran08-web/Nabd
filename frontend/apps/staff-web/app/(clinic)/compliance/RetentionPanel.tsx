"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./compliance.module.css";
import StatusPill from "../../components/ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import { api, ApiError } from "../../lib/api";
import { formatClinicDate } from "../../lib/clinicTime";
import { useClinicTimeZone } from "../../lib/useClinicTimeZone";
import { loadProblem, openHolds, policyState, TONE, waitingOnDpo, type LegalHold, type RetentionOverview } from "./retentionRules";

// PLT-049. How long the clinic's market keeps each kind of data, the last nightly runs, and the open legal holds. Read only: no control here
// changes a period (the page is already gated on compliance:view).
export default function RetentionPanel() {
  const t = useTranslations("common.retention");
  const tz = useClinicTimeZone();
  const [data, setData] = useState<{ overview: RetentionOverview; holds: LegalHold[] } | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const [overview, holds] = await Promise.all([api.get<RetentionOverview>("/privacy/retention"), api.get<LegalHold[]>("/privacy/legal-holds")]);
      setData({ overview, holds });
    } catch (e) {
      setError(t(loadProblem(e instanceof ApiError ? e.status : 0)));
    }
  }, [t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const waiting = data ? waitingOnDpo(data.overview.policies) : 0;
  return (
    <section className={styles.card} aria-labelledby="rt-h" id="retention">
      <h2 id="rt-h" className={styles.h2}>{t("title")}</h2>
      <p className={styles.muted}>{t("intro")}</p>
      {data === null && !error ? <Skeleton rows={4} label={t("loading")} />
        : error ? <ErrorState message={error} onRetry={() => void load()} />
        : data!.overview.policies.length === 0 ? <EmptyState icon="shield" title={t("empty")} hint={t("emptyHint")} />
        : (
          <>
            {waiting > 0 && <div className={styles.muted} role="status">{t("waiting", { count: waiting })}</div>}
            <ul className={styles.history} aria-label={t("title")}>
              {data!.overview.policies.map((p) => {
                const s = policyState(p);
                return (
                  <li key={p.dataClass} data-testid="retention-policy">
                    <strong>{t(`class.${p.dataClass}`)}</strong>{" "}
                    <StatusPill tone={TONE[s]} label={t(`state.${s}`)} />
                    <div className={styles.muted}>
                      {p.retentionPeriod ? t("period", { period: p.retentionPeriod }) : t("noPeriod")}
                      {p.floorPeriod ? ` · ${t("floor", { period: p.floorPeriod })}` : ""}
                    </div>
                  </li>
                );
              })}
            </ul>
            <h3 className={styles.h2}>{t("holdsTitle")}</h3>
            {openHolds(data!.holds).length === 0 ? <p className={styles.muted}>{t("noHolds")}</p> : (
              <ul className={styles.history} aria-label={t("holdsTitle")}>
                {openHolds(data!.holds).map((h) => (
                  <li key={h.id}>{t(`scope.${h.scope}`)} <span className={styles.muted}>{formatClinicDate(h.placedAt, undefined, tz)}</span></li>
                ))}
              </ul>
            )}
            <h3 className={styles.h2}>{t("runsTitle")}</h3>
            {data!.overview.lastRuns.length === 0 ? <p className={styles.muted}>{t("noRuns")}</p> : (
              <ul className={styles.history} aria-label={t("runsTitle")}>
                {data!.overview.lastRuns.map((r) => (
                  <li key={r.runAt}>{formatClinicDate(r.runAt, undefined, tz)} <span className={styles.muted}>{t("run", { anonymised: r.anonymised, held: r.skippedHold, errors: r.errors, notices: r.notices })}</span></li>
                ))}
              </ul>
            )}
          </>
        )}
    </section>
  );
}
