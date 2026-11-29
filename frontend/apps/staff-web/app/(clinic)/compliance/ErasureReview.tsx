"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./compliance.module.css";
import Dialog from "../../components/ui/Dialog";
import { ErrorState, Skeleton } from "../../components/ui/StateViews";
import { api, ApiError, intentKeys } from "../../lib/api";
import { formatClinicDate } from "../../lib/clinicTime";
import { can } from "../../lib/permissions";
import { requestStepUpToken } from "../../lib/stepUp";
import { useClinicTimeZone } from "../../lib/useClinicTimeZone";
import { canApproveErasure, erasureProblem, erasureSummary, type DsrItem, type ErasurePreview } from "./privacyRules";

const WHEN: Intl.DateTimeFormatOptions = { day: "2-digit", month: "short", year: "numeric", hour: "2-digit", minute: "2-digit" };

// PLT-048 (prototype 'owner.privacy', erasure review): what an erasure would delete and what the law makes the clinic keep, the 48-hour
// notice, and the approval (compliance:approve + an authenticator code that names this request). Nothing runs from this screen: the
// server runs the erasure after the notice.
export default function ErasureReview({ item, onClose, onChanged }: { item: DsrItem; onClose: () => void; onChanged: () => void }) {
  const t = useTranslations("common.privacyRequests.erasure");
  const tz = useClinicTimeZone();
  const keys = useRef(intentKeys()); // one Idempotency-Key per approval; a retry after a timeout reuses it
  const [p, setP] = useState<ErasurePreview | null>(null);
  const [loadError, setLoadError] = useState(false);
  const [code, setCode] = useState("");
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const mayApprove = can("compliance:approve");

  const load = useCallback(async () => {
    setLoadError(false);
    try { setP(await api.get<ErasurePreview>(`/privacy/requests/${item.requestId}/erasure-preview`)); } catch { setLoadError(true); }
  }, [item.requestId]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function approve(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setProblem(null);
    const target = `erasure-approve:${item.requestId}`;
    const token = await requestStepUpToken(code, target);
    if ("error" in token) { setProblem(token.error); setBusy(false); return; }
    try {
      await api.post(`/privacy/requests/${item.requestId}/approve-erasure`, note.trim() ? { note: note.trim() } : {},
        { headers: { "X-Step-Up-Token": token.token }, idempotencyKey: keys.current.get("approve", { id: item.requestId }) });
      keys.current.done("approve");
      setCode("");
      await load();
      onChanged();
    } catch (err) {
      setProblem(t(`problem.${erasureProblem(err instanceof ApiError ? err.status : 0, err instanceof ApiError ? err.code : null)}`));
      if (err instanceof ApiError && err.status >= 400 && err.status < 500) { keys.current.done("approve"); void load(); }
    } finally { setBusy(false); }
  }

  const sum = p ? erasureSummary(p) : null;
  return (
    <Dialog title={t("title", { name: item.patientName })} onClose={onClose} size="lg">
      {loadError ? <ErrorState message={t("loadError")} onRetry={() => void load()} />
        : !p || !sum ? <Skeleton rows={4} label={t("loading")} />
        : (
          <>
            <p className={styles.muted}>{t("intro")}</p>
            {p.blockedReason && <div role="alert" className={styles.req}>{t("blocked")}</div>}
            {p.scheduledFor && <div role="status" className={styles.req}><strong>{t("scheduled", { date: formatClinicDate(p.scheduledFor, WHEN, tz) })}</strong>
              {p.status === "awaiting_notice" && <div className={styles.muted}>{t("awaitingNotice")}</div>}</div>}
            <h3>{t("erasedHeading")}</h3>
            <p>{t("erasedLine", { rows: sum.erased })} {t("deidentifiedLine", { rows: sum.deidentified })}</p>
            <h3>{t("retainedHeading")}</h3>
            {sum.retained.length === 0 ? <p className={styles.muted}>{t("retainedNone")}</p> : (
              <ul aria-label={t("retainedHeading")}>
                {sum.retained.map((r) => (
                  <li key={r.dataClass}>{t(`class.${r.dataClass}`, { rows: r.rows })} {r.years ? t("years", { years: r.years }) : t("asLawRequires")}</li>
                ))}
              </ul>
            )}
            {p.steps.length > 0 && (
              <>
                <h3>{t("stepsHeading")}</h3>
                <ul aria-label={t("stepsHeading")}>
                  {p.steps.map((s) => <li key={s.module}>{s.module}: {t(`step.${s.status}`)}{s.status === "failed" ? ` · ${t("attempts", { n: s.attempts })}` : ""}</li>)}
                </ul>
              </>
            )}
            {mayApprove && canApproveErasure(item, p) && (
              <form onSubmit={approve} className={styles.actions}>
                <label htmlFor="er-note" className={styles.muted}>{t("noteLabel")}</label>
                <textarea id="er-note" className={styles.textarea} maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} />
                <label htmlFor="er-code" className={styles.muted}>{t("codeLabel")}</label>
                <input id="er-code" className={styles.input} inputMode="numeric" autoComplete="one-time-code" maxLength={6} value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} />
                <button type="submit" className={styles.primary} disabled={busy || code.length !== 6}>{busy ? t("approving") : t("approve")}</button>
              </form>
            )}
            {problem && <div role="alert" className={styles.muted}>{problem}</div>}
          </>
        )}
    </Dialog>
  );
}
