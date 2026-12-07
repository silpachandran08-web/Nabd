"use client";

import { useState } from "react";
import { useInfiniteQuery, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import styles from "../billing.module.css";
import { api, reasonText } from "../../../lib/api";
import { getter, key, prefix } from "../../../lib/query";
import { can } from "../../../lib/permissions";
import { useHasMounted } from "../../../lib/useHasMounted";
import ClaimPanel from "./ClaimPanel";
import { BOARD_FILTERS, formatMinor, nextPageQuery, type ClaimPage, type Receivables } from "./claimsModel";

/** FIN-038 billing.claims: the claims board (status filter, cursor paging), the claim's panel and the TPA receivables tab. insurance:view reads, insurance:edit acts, reports:view sees receivables. */
export default function ClaimsBoard() {
  const t = useTranslations("billing.claims");
  const mounted = useHasMounted();
  const [tab, setTab] = useState<"board" | "receivables">("board");
  const [status, setStatus] = useState("");
  const [open, setOpen] = useState<string | null>(null);
  const showReceivables = mounted && can("reports:view");
  return (
    <main>
      <div className={styles.headerActions}>
        <h1 className={styles.title}>{t("title")}</h1>
      </div>
      {showReceivables && (
        <div className={styles.headerActions} role="group" aria-label={t("tabs")}>
          {(["board", "receivables"] as const).map((x) => (
            <button key={x} type="button" aria-pressed={tab === x} className={tab === x ? styles.btnTap : styles.btnTapAlt} onClick={() => setTab(x)}>{t(`tab.${x}`)}</button>
          ))}
        </div>
      )}
      {tab === "receivables" && showReceivables ? <ReceivablesTab /> : <Board status={status} setStatus={setStatus} open={open} setOpen={setOpen} />}
    </main>
  );
}

function Board({ status, setStatus, open, setOpen }: { status: string; setStatus: (s: string) => void; open: string | null; setOpen: (id: string | null) => void }) {
  const t = useTranslations("billing.claims");
  const qc = useQueryClient();
  const q = useInfiniteQuery({
    queryKey: key("insurance-claims", { status }),
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) => api.get<ClaimPage>(`/insurance/claims${nextPageQuery(status, pageParam)}`, { signal }),
    getNextPageParam: (last) => last.nextCursor,
  });
  const rows = q.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <>
      <div className={styles.headerActions} role="group" aria-label={t("filter")}>
        {BOARD_FILTERS.map((s) => (
          <button key={s || "all"} type="button" aria-pressed={status === s} className={status === s ? styles.btnTap : styles.btnTapAlt} onClick={() => { setStatus(s); setOpen(null); }}>
            {s ? t(`status.${s}`) : t("all")}
          </button>
        ))}
      </div>
      <div className={styles.card}>
        {q.isPending ? <div className={styles.line}><span className={styles.state}>{t("loading")}</span></div>
          : q.isError ? <div className={styles.line}><span className={styles.state} role="alert">{t("loadFailed")}</span>
            <button type="button" className={styles.btnTapAlt} onClick={() => void q.refetch()}>{t("retry")}</button></div>
          : rows.length === 0 ? <div className={styles.line}><span className={styles.state}>{t("empty")}</span></div>
          : rows.map((c) => (
            <div key={c.claimId}>
              <div className={styles.line}>
                <div className={styles.rowMain}>
                  <div className={styles.rowName}>{c.payerName} · {formatMinor(c.claimedMinor, c.currency)}</div>
                  <div className={styles.rowSub}>
                    {t(`status.${c.status}`)}{c.externalRef ? ` · ${c.externalRef}` : ""} · {t("paidOutstanding", { paid: formatMinor(c.paidMinor, c.currency), outstanding: formatMinor(c.outstandingMinor, c.currency) })}
                  </div>
                </div>
                <button type="button" className={styles.btnTapAlt} aria-expanded={open === c.claimId} onClick={() => setOpen(open === c.claimId ? null : c.claimId)}>
                  {open === c.claimId ? t("close") : t("open")}
                </button>
              </div>
              {open === c.claimId && <ClaimPanel claimId={c.claimId} onChanged={() => void qc.invalidateQueries({ queryKey: prefix("insurance-claims") })} />}
            </div>
          ))}
        {q.hasNextPage && (
          <div className={styles.line}>
            <button type="button" className={styles.btnTapAlt} disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>{q.isFetchingNextPage ? t("loading") : t("more")}</button>
          </div>
        )}
      </div>
    </>
  );
}

function ReceivablesTab() {
  const t = useTranslations("billing.claims");
  const q = useQuery({ queryKey: key("insurance-receivables"), queryFn: getter<Receivables>("/insurance/receivables") });
  if (q.isPending) return <div className={styles.state}>{t("loading")}</div>;
  if (q.isError) return <div className={styles.state} role="alert">{reasonText(q.error, t("loadFailed"))}</div>;
  if (q.data.items.length === 0) return <div className={styles.state}>{t("receivables.empty")}</div>;
  return (
    <div className={styles.card}>
      {q.data.items.map((p) => (
        <div key={`${p.payerId}-${p.currency}`} className={styles.line}>
          <div className={styles.rowMain}>
            <div className={styles.rowName}>{p.payerName} · {formatMinor(p.buckets.totalMinor, p.currency)}</div>
            <div className={styles.rowSub}>
              {t("receivables.buckets", {
                b1: formatMinor(p.buckets.days0to30Minor, p.currency), b2: formatMinor(p.buckets.days31to60Minor, p.currency),
                b3: formatMinor(p.buckets.days61to90Minor, p.currency), b4: formatMinor(p.buckets.daysOver90Minor, p.currency), n: p.claimCount,
              })}
            </div>
          </div>
        </div>
      ))}
    </div>
  );
}
