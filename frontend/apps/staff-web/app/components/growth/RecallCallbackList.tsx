"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import { getStaffId } from "../../lib/session";
import styles from "../../(clinic)/setup/setup.module.css";
import { canLogOutcome, OUTCOMES, outcomeBody, telHref, type CallbackItem, type CallbackPage, type Outcome } from "./recallCallbacks";

// COM-055: recalls nobody has answered (status 'callback') plus missed follow-ups, most overdue first. Everyone with queue:view reads
// (a doctor without queue:edit sees only their own via doctorId); the call-outcome buttons exist only with queue:edit.
export default function RecallCallbackList() {
  const t = useTranslations("shell.recallCallbacks");
  const canEdit = can("queue:edit");
  // DOC: a doctor without the desk grant sees only their own overdue recalls (the screen also filters server-side by doctorId).
  const doctorId = !canEdit && can("clinical:edit") ? getStaffId() ?? undefined : undefined;
  const [items, setItems] = useState<CallbackItem[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(async (cursor?: string) => {
    setError(null);
    const q = new URLSearchParams();
    if (doctorId) q.set("doctorId", doctorId);
    if (cursor) q.set("cursor", cursor);
    try {
      const page = await api.get<CallbackPage>(`/recalls/callbacks${q.size ? `?${q}` : ""}`);
      setItems((cur) => (cursor && cur ? [...cur, ...page.items] : page.items));
      setNext(page.nextCursor);
    } catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [doctorId, t]);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);

  async function log(i: CallbackItem, o: Outcome) {
    if (!i.recallId) return;
    setBusy(i.recallId); setMsg(null);
    try { await api.post(`/recalls/${i.recallId}/call-outcomes`, outcomeBody(o)); setMsg(t("logged")); await load(); }
    catch (e) { setMsg(errorText(e, t("logFailed"))); }
    finally { setBusy(null); }
  }

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {error ? <ErrorState message={error} onRetry={() => void load()} />
        : items === null ? <Skeleton rows={4} label={t("loading")} />
        : items.length === 0 ? <EmptyState title={t("none")} />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr><th scope="col">{t("col.patient")}</th><th scope="col">{t("col.doctor")}</th><th scope="col">{t("col.reason")}</th><th scope="col">{t("col.due")}</th><th scope="col">{t("col.messages")}</th><th scope="col">{t("col.last")}</th><th scope="col" /></tr></thead>
              <tbody>
                {items.map((i) => {
                  const tel = telHref(i.patient.phone);
                  const key = i.recallId ?? i.appointmentId ?? i.patient.id;
                  return (
                    <tr key={`${i.kind}-${key}`}>
                      <td>{i.patient.name}<div className={styles.hint}>{i.patient.phone ?? t("noPhone")}</div></td>
                      <td>{i.doctor?.name ?? ""}</td>
                      <td>{i.kind === "missed_follow_up" ? t("missedFollowUp") : i.reasonLabel ?? t("followUp")}</td>
                      <td>{i.dueDate}<div className={styles.hint}>{t("overdue", { days: i.daysOverdue })}</div></td>
                      <td>{i.messagesSent}</td>
                      <td>
                        {i.lastOutcome ? t(`outcome.${i.lastOutcome}`) : t("noCalls")}
                        {i.attempts > 0 && <div className={styles.hint}>{t("attempts", { count: i.attempts })}{i.tryAgainDate ? ` · ${t("tryAgain", { date: i.tryAgainDate })}` : ""}</div>}
                      </td>
                      <td>
                        {tel && <a className={styles.btn} style={{ minBlockSize: 44, display: "inline-flex", alignItems: "center" }} href={tel}>{t("call")}</a>}
                        {canEdit && canLogOutcome(i) && (
                          <select aria-label={t("logOutcome")} className={styles.select} style={{ minBlockSize: 44 }} disabled={busy === i.recallId} value=""
                            onChange={(e) => { if (e.target.value) void log(i, e.target.value as Outcome); }}>
                            <option value="">{t("logOutcome")}</option>
                            {OUTCOMES.map((o) => <option key={o} value={o}>{t(`outcome.${o}`)}</option>)}
                          </select>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      {next && !error && <div className={styles.actions}><button className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => void load(next)}>{t("more")}</button></div>}
      {msg && <div role="status" className={styles.hint}>{msg}</div>}
    </div>
  );
}
