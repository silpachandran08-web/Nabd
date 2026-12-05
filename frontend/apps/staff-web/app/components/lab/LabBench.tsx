"use client";

// PHL-046: the bench receive box (focus on load; a scanner types the accession and presses Enter) with received / missing counts
// against a transfer manifest, and the sample timeline drawer with the reject action for the lab's result permission.
import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { api, errorText, intentKeys } from "../../lib/api";
import { getPermissions } from "../../lib/session";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import {
  REJECT_REASONS, canReject, parseAccessions, rejectBody,
  type Manifest, type ReceiptResult, type RejectReason, type Timeline,
} from "../../lib/labBench";
import styles from "../../(clinic)/setup/setup.module.css";
import lab from "./lab.module.css";

export default function LabBench() {
  const t = useTranslations("shell.lab.bench");
  const can = getPermissions();
  const canReceive = can.includes("lab:collect");
  const canReject_ = can.includes("lab:result");
  const input = useRef<HTMLInputElement>(null);
  const keys = useRef(intentKeys());
  const [text, setText] = useState("");
  const [manifestId, setManifestId] = useState("");
  const [manifests, setManifests] = useState<Manifest[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [last, setLast] = useState<ReceiptResult | null>(null);
  const [timeline, setTimeline] = useState<{ data?: Timeline; loading: boolean; error?: string } | null>(null);
  const [reason, setReason] = useState<RejectReason>("haemolysed");
  const [note, setNote] = useState("");
  const [rejectNote, setRejectNote] = useState<string | null>(null);

  useEffect(() => {
    input.current?.focus();
    if (canReceive) api.get<{ items: Manifest[] }>("/lab/manifests").then((r) => setManifests(r.items)).catch(() => setManifests([]));
  }, [canReceive]);

  if (!canReceive && !can.includes("lab:view")) return null;

  async function receive() {
    const accessions = parseAccessions(text);
    if (!accessions.length) return;
    setBusy(true);
    setError(null);
    const body = { accessions, ...(manifestId ? { manifestId } : {}) };
    try {
      const r = await api.post<ReceiptResult>("/lab/samples/receipts", body, { idempotencyKey: keys.current.get("receive", body) });
      keys.current.done("receive");
      setLast(r);
      setText("");
      if (manifestId && r.missing.length === 0) setManifests((m) => m.filter((x) => x.id !== manifestId));
    } catch (e) {
      setError(errorText(e, t("failed")));
    } finally {
      setBusy(false);
      input.current?.focus();
    }
  }

  async function openTimeline(accession: string) {
    setRejectNote(null);
    setTimeline({ loading: true });
    try {
      setTimeline({ loading: false, data: await api.get<Timeline>(`/lab/samples/${encodeURIComponent(accession)}/events`) });
    } catch (e) {
      setTimeline({ loading: false, error: errorText(e, t("timelineFailed")) });
    }
  }

  async function reject(sampleId: string, accession: string) {
    const body = rejectBody(reason, note);
    if (!body) { setRejectNote(t("noteRequired")); return; }
    setBusy(true);
    setRejectNote(null);
    try {
      const r = await api.post<{ patientNotice?: string }>(`/lab/samples/${sampleId}/reject`, body, { idempotencyKey: keys.current.get("reject:" + sampleId, body) });
      keys.current.done("reject:" + sampleId);
      setNote("");
      setRejectNote(t(`notice.${r.patientNotice ?? "none"}` as never));
      await openTimeline(accession);
    } catch (e) {
      setRejectNote(errorText(e, t("rejectFailed")));
    } finally {
      setBusy(false);
    }
  }

  const tl = timeline?.data;
  return (
    <section className={styles.card} aria-labelledby="bench-title">
      <h2 id="bench-title">{t("title")}</h2>
      {canReceive && (
        <>
          <label htmlFor="bench-scan">{t("scanLabel")}</label>
          <input id="bench-scan" ref={input} className={lab.target} value={text} autoComplete="off" disabled={busy}
            onChange={(e) => setText(e.target.value)} onKeyDown={(e) => { if (e.key === "Enter") { e.preventDefault(); void receive(); } }} />
          {manifests.length > 0 && (
            <label className={lab.target}>
              {t("manifest")}{" "}
              <select value={manifestId} onChange={(e) => setManifestId(e.target.value)}>
                <option value="">{t("noManifest")}</option>
                {manifests.map((m) => <option key={m.id} value={m.id}>{m.fromLocation} ({m.accessions.length})</option>)}
              </select>
            </label>
          )}
          <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={busy || !parseAccessions(text).length} onClick={() => void receive()}>{t("receive")}</button>
        </>
      )}
      {error && <ErrorState message={error} onRetry={() => void receive()} retryLabel={t("retry")} />}
      {!last && !error && <EmptyState title={t("emptyTitle")} hint={t("emptyHint")} />}
      {last && (
        <div role="status" aria-live="polite">
          <p>{t("counts", { received: last.received.length, missing: last.missing.length, unknown: last.unknown.length, blocked: last.notReceivable.length })}</p>
          <ul>
            {last.received.map((a) => (
              <li key={a}><strong>{a}</strong>{" "}<button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => void openTimeline(a)}>{t("timeline")}</button></li>
            ))}
            {last.unknown.map((a) => <li key={a}>{a}: {t("unknown")}</li>)}
            {last.notReceivable.map((a) => <li key={a}>{a}: {t("notReceivable")}</li>)}
            {last.missing.map((a) => <li key={a}>{a}: {t("missing")}</li>)}
          </ul>
        </div>
      )}
      {timeline && (
        <aside aria-label={t("timeline")} className={styles.card}>
          <button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => setTimeline(null)}>{t("close")}</button>
          {timeline.loading && <Skeleton rows={3} label={t("timelineLoading")} />}
          {timeline.error && <ErrorState message={timeline.error} />}
          {tl && (
            <>
              <h3>{tl.accession} · {t(`status.${tl.status}` as never)}</h3>
              <ol>
                {tl.events.map((e, i) => (
                  <li key={i}>{new Date(e.at).toLocaleString()} · {t(`status.${e.toStatus}` as never)}{e.actorName ? ` · ${e.actorName}` : ""}{e.note ? ` · ${e.note}` : ""}</li>
                ))}
              </ol>
              {canReject_ && canReject(tl.status) && (
                <fieldset>
                  <legend>{t("rejectTitle")}</legend>
                  <label className={lab.target}>{t("reason")}{" "}
                    <select value={reason} onChange={(e) => setReason(e.target.value as RejectReason)}>
                      {REJECT_REASONS.map((r) => <option key={r} value={r}>{t(`reasons.${r}` as never)}</option>)}
                    </select>
                  </label>
                  <label className={lab.target}>{t("note")}{" "}
                    <input value={note} maxLength={500} onChange={(e) => setNote(e.target.value)} />
                  </label>
                  <button type="button" className={`${styles.btn} ${lab.target}`} disabled={busy} onClick={() => void reject(tl.sampleId, tl.accession)}>{t("reject")}</button>
                </fieldset>
              )}
              {rejectNote && <div role="status">{rejectNote}</div>}
            </>
          )}
        </aside>
      )}
    </section>
  );
}
