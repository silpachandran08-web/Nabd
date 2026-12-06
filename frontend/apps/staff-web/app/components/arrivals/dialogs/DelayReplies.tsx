"use client";

// ACC-024: what the desk sees after a delay broadcast: how many were told, and each patient's OK / Reschedule / Cancel reply.
// GET /doctors/{id}/delay/{delayId}/responses (queue:view), refreshed every 10 s while the dialog is open.
import { useQuery } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import type { DelayResponsesResponse } from "@nabd/api-client/generated";
import styles from "../arrivals.module.css";
import Dialog from "../../ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../../ui/StateViews";
import { getter, key } from "../../../lib/query";

const POLL_MS = 10_000;

export function DelayReplies({ doctorId, delayId, doctorName, onClose }: { doctorId: string; delayId: string; doctorName?: string; onClose: () => void }) {
  const t = useTranslations("arrivals.delay.replies");
  const q = useQuery({
    queryKey: key("doctor-delay", { doctorId, delayId, replies: true }),
    queryFn: getter<DelayResponsesResponse>(`/doctors/${doctorId}/delay/${delayId}/responses`),
    refetchInterval: POLL_MS, retry: false,
  });
  const items = q.data?.items ?? [];
  const counts = q.data?.counts ?? {};
  return (
    <Dialog title={t("title", { name: doctorName ?? "" })} onClose={onClose}>
      {q.isLoading ? <Skeleton rows={4} label={t("loading")} />
        : q.isError ? <ErrorState message={t("loadFail")} onRetry={() => void q.refetch()} />
        : items.length === 0 ? <EmptyState icon="users" title={t("emptyTitle")} hint={t("emptyHint")} />
        : (
          <>
            <p className={styles.muted} data-testid="delay-counts">
              {t("counts", { told: (counts.queued ?? 0) + (counts.sent ?? 0) + (counts.delivered ?? 0), replied: counts.responded ?? 0, held: counts.held ?? 0, noConsent: counts.skipped_no_consent ?? 0 })}
            </p>
            <ul className={styles.searchResults} data-testid="delay-replies">
              {items.map((i, n) => (
                <li key={`${i.appointmentId ?? n}`} className={styles.searchResultRow}>
                  <span>{i.displayName}</span>
                  <span className={styles.muted}>{i.response && t.has(`reply.${i.response}`) ? t(`reply.${i.response}`) : t.has(`status.${i.status}`) ? t(`status.${i.status}`) : (i.status ?? "")}</span>
                </li>
              ))}
            </ul>
          </>
        )}
      <div className={styles.modalActions}>
        <button type="button" className={styles.cancelBtn} onClick={onClose}>{t("close")}</button>
      </div>
    </Dialog>
  );
}
