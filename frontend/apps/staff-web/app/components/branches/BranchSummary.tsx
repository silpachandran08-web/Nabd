"use client";
// PLT-025 owner.overview: every branch's visits, revenue, no-shows and median wait side by side, plus a combined total, for today, 7
// or 30 days. The server reads the OPS-010 rollups only; it answers the owner alone, so the section is absent for everyone else.
import { useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { reasonText } from "../../lib/api";
import { getter, key } from "../../lib/query";
import { RANGES, formatMinor, type Range, type Summary } from "./branches";
import styles from "./branches.module.css";

export default function BranchSummary() {
  const t = useTranslations("billing.branches.summary");
  const locale = useLocale();
  const [range, setRange] = useState<Range>("today");
  const q = useQuery({ queryKey: key("owner-branch-summary", { range }), queryFn: getter<Summary>(`/owner/branches/summary?range=${range}`) });
  const wait = (m: number | null) => (m == null ? t("noWait") : t("waitUnit", { min: m }));

  return (
    <section className={styles.card} aria-labelledby="branch-summary-h" data-testid="branch-summary-section">
      <div className={styles.row}>
        <h3 id="branch-summary-h" className={styles.h3}>{t("title")}</h3>
        <div className={styles.actions} role="group" aria-label={t("rangeLabel")}>
          {RANGES.map((r) => (
            <button key={r} type="button" className={r === range ? styles.btn : styles.btnGhost} aria-pressed={r === range} onClick={() => setRange(r)}>{t(`range.${r}`)}</button>
          ))}
        </div>
      </div>
      {q.isPending ? <Skeleton rows={3} label={t("loading")} />
        : q.isError ? <ErrorState message={reasonText(q.error, t("loadFailed"))} onRetry={() => void q.refetch()} />
        : q.data.branches.length === 0 ? <EmptyState icon="info" title={t("empty")} />
        : (
          <>
            <p className={styles.muted}>{q.data.range === "today" ? q.data.date : t("from", { from: q.data.from, to: q.data.date })}</p>
            <div role="table" aria-label={t("title")} className={styles.invoices}>
              <div role="row" className={styles.row}>
                <strong role="columnheader">{t("branch")}</strong><strong role="columnheader">{t("visits")}</strong><strong role="columnheader">{t("revenue")}</strong>
                <strong role="columnheader">{t("noShows")}</strong><strong role="columnheader">{t("wait")}</strong>
              </div>
              {q.data.branches.map((b) => (
                <div role="row" key={b.tenantId} className={styles.row} data-testid="summary-row">
                  <span role="cell">{b.label}</span><span role="cell">{b.visits}</span><span role="cell">{formatMinor(b.revenueMinor, b.currency, locale)}</span>
                  <span role="cell">{b.noShows}</span><span role="cell">{wait(b.medianWaitMin)}</span>
                </div>
              ))}
              <div role="row" className={styles.row} data-testid="summary-total">
                <strong role="cell">{t("total")}</strong><strong role="cell">{q.data.total.visits}</strong><strong role="cell">{formatMinor(q.data.total.revenueMinor, q.data.total.currency, locale)}</strong>
                <strong role="cell">{q.data.total.noShows}</strong><strong role="cell">{wait(q.data.total.medianWaitMin)}</strong>
              </div>
            </div>
          </>
        )}
    </section>
  );
}
