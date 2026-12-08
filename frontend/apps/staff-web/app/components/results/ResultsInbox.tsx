"use client";

// CLN-015 (doctor.results): the doctor's one inbox for released lab results and outside reports. Critical values first with the lab's
// countdown; a critical value is acknowledged with a read-back, anything else is marked reviewed (shortcut key R). "Message patient"
// sends a secure link (the WhatsApp text names nothing); "Add to next visit" puts the item in the next visit's summary.
// Live on the SSE topic "results" (ids only: a delta refetches); polls every 15 s while there is no stream. A refetch keeps the list on screen.
import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from "react";
import { useTranslations } from "next-intl";
import styles from "./results.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import Dialog from "../ui/Dialog";
import { api, ApiError, errorText, intentKeys, reasonText } from "../../lib/api";
import { can } from "../../lib/permissions";
import { useLiveRefresh } from "../../lib/live";
import { usePolling } from "../../lib/usePolling";
import { formatClinicDate, formatClinicTime } from "../../lib/clinicTime";
import {
  ackBody, ackProblem, countdown, FILTERS, isReviewKey, MAX_PAGES, mergePages, messageBody, messageProblem, needsReadBack, refusalKey,
  type InboxFilter, type ResultItem, type ResultsPage,
} from "../../lib/resultsInbox";

const LANGS = [["", "default"], ["en", "English"], ["hi", "हिन्दी"], ["hi-Latn", "Hinglish"], ["ta", "தமிழ்"], ["ml", "മലയാളം"], ["bn", "বাংলা"], ["kn", "ಕನ್ನಡ"], ["te", "తెలుగు"]] as const;

export default function ResultsInbox() {
  const t = useTranslations("shell.results");
  const canAct = can("clinical:edit");
  const [filter, setFilter] = useState<InboxFilter>("new");
  const [pages, setPages] = useState<ResultsPage[] | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const [readBack, setReadBack] = useState("");
  const [addNext, setAddNext] = useState(false);
  const [messaging, setMessaging] = useState(false);
  const [text, setText] = useState("");
  const [lang, setLang] = useState("");
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<{ text: string; error: boolean } | null>(null);
  const seq = useRef(0);
  const keys = useRef(intentKeys());
  const readBackRef = useRef<HTMLTextAreaElement>(null);

  const load = useCallback(async () => {
    const my = ++seq.current;
    try {
      const got: ResultsPage[] = [];
      let cursor: string | undefined;
      for (let i = 0; i < MAX_PAGES; i++) {
        const p = await api.get<ResultsPage>(`/clinical/results-inbox?filter=${filter}&limit=25${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`);
        got.push(p);
        cursor = p.nextCursor ?? undefined;
        if (!cursor) break;
      }
      if (my !== seq.current) return;
      setPages(got);
      setLoadError(null);
    } catch (e) {
      if (my === seq.current && !(e instanceof ApiError && e.status === 401)) setLoadError(errorText(e, t("loadFailed")));
    }
  }, [filter, t]);

  useEffect(() => { void Promise.resolve().then(() => { setPages(null); return load(); }); }, [load]);
  useLiveRefresh(["results-inbox"], load);
  usePolling(load, 15_000);
  useEffect(() => { const tick = setInterval(() => setNow(Date.now()), 1000); return () => clearInterval(tick); }, []);

  const items = useMemo(() => (pages ? mergePages(pages) : []), [pages]);
  const counts = pages?.[0];
  const selected = items.find((r) => r.id === selectedId) ?? items[0] ?? null;
  const hasMore = !!pages && pages.length >= MAX_PAGES && !!pages[pages.length - 1].nextCursor;

  const select = (r: ResultItem) => { setSelectedId(r.id); setReadBack(""); setAddNext(false); setMessaging(false); setNotice(null); };

  const refusal = (e: unknown, fallback: string): string => {
    if (e instanceof ApiError) {
      const code = typeof e.problem.code === "string" ? e.problem.code : typeof e.problem.type === "string" ? e.problem.type.split("/").pop() : null;
      const k = refusalKey(e.status, code);
      if (k) return t(`refusal.${k}`);
    }
    return reasonText(e, fallback);
  };

  const acknowledge = useCallback(async (r: ResultItem, rb: string, next: boolean) => {
    const problem = ackProblem(r, rb);
    if (problem) { setNotice({ text: t(`problem.${problem}`), error: true }); if (problem === "readBackMissing") readBackRef.current?.focus(); return; }
    setBusy(true);
    setNotice(null);
    try {
      const body = ackBody(r, rb, next);
      await api.post(`/clinical/results-inbox/${r.id}/acknowledge`, body, { idempotencyKey: keys.current.get("ack", { id: r.id, ...body }) });
      setNotice({ text: needsReadBack(r) ? t("acknowledged") : t("reviewed"), error: false });
      setReadBack("");
      setAddNext(false);
      await load();
    } catch (e) {
      setNotice({ text: refusal(e, t("actionFailed")), error: true });
      void load();
    } finally { setBusy(false); }
  }, [load, t]); // eslint-disable-line react-hooks/exhaustive-deps

  // R acknowledges: a handler on the page (not window), so it fires with focus anywhere inside the inbox.
  const onKeyDown = (e: ReactKeyboardEvent) => {
    if (!canAct || !selected || selected.status !== "new" || !isReviewKey(e)) return;
    e.preventDefault();
    if (needsReadBack(selected)) readBackRef.current?.focus(); // a critical value is never closed by one key
    else void acknowledge(selected, "", addNext);
  };

  const send = async (r: ResultItem) => {
    const problem = messageProblem(text);
    if (problem) { setNotice({ text: t(`problem.${problem}`), error: true }); return; }
    setBusy(true);
    setNotice(null);
    try {
      const body = messageBody(text, lang || null);
      await api.post(`/clinical/results-inbox/${r.id}/message`, body, { idempotencyKey: keys.current.get("message", { id: r.id, ...body }) });
      setNotice({ text: t("messageSent"), error: false });
      setMessaging(false);
      setText("");
      await load();
    } catch (e) {
      setNotice({ text: refusal(e, t("actionFailed")), error: true });
    } finally { setBusy(false); }
  };

  const flagLabel = (r: ResultItem) => t(`flag.${r.flag}`);
  const flagClass = (r: ResultItem) => (r.flag === "critical" ? styles.flagCritical : r.flag === "abnormal" ? styles.flagAbnormal : styles.flagNormal);

  return (
    <main onKeyDown={onKeyDown}>
      <h1>{t("title")}{counts && counts.newCount > 0 ? ` (${t("newCount", { n: counts.newCount })})` : ""}</h1>
      <div className={styles.tabs} role="tablist" aria-label={t("filters")}>
        {FILTERS.map((f) => (
          <button key={f} type="button" role="tab" aria-selected={filter === f} className={filter === f ? styles.tabOn : styles.tab} onClick={() => { setFilter(f); setSelectedId(null); setNotice(null); }}>
            {t(`filter.${f}`)}{f === "critical" && counts && counts.criticalCount > 0 ? ` (${counts.criticalCount})` : ""}
          </button>
        ))}
      </div>
      {notice && <p className={notice.error ? styles.noticeError : styles.notice} role={notice.error ? "alert" : "status"}>{notice.text}</p>}

      {loadError && !pages ? <ErrorState message={loadError} onRetry={() => void load()} retryLabel={t("retry")} />
        : !pages ? <Skeleton rows={6} label={t("loading")} />
        : items.length === 0 ? <EmptyState icon="check" title={t(`empty.${filter}`)} />
        : (
          <div className={styles.split}>
            <ul className={styles.list} aria-label={t("listLabel")}>
              {items.map((r) => {
                const clock = needsReadBack(r) ? countdown(r.ackDueAt, now) : null;
                return (
                  <li key={r.id}>
                    <button type="button" className={`${r.id === selected?.id ? styles.rowOn : styles.row} ${needsReadBack(r) ? styles.rowCrit : ""}`} aria-current={r.id === selected?.id} onClick={() => select(r)} data-testid={`result-${r.id}`}>
                      <span className={styles.top}><span className={styles.name}><bdi>{r.patient}</bdi></span><span className={flagClass(r)}>{flagLabel(r)}</span></span>
                      <span className={styles.sub}>{r.test}{r.value ? `: ${r.value}` : ""}</span>
                      <span className={styles.sub}>
                        {formatClinicDate(r.releasedAt)} <bdi dir="ltr">{formatClinicTime(r.releasedAt)}</bdi>
                        {r.status !== "new" && ` · ${t(`status.${r.status}`)}`}
                      </span>
                      {clock && <span className={styles.clock} role="timer" aria-label={t("clockLabel")}>{clock.overdue ? t("overdue", { time: clock.text }) : t("dueIn", { time: clock.text })}</span>}
                    </button>
                  </li>
                );
              })}
              {hasMore && <li className={styles.sub}>{t("moreOnServer")}</li>}
            </ul>

            {selected && (
              <section className={styles.detail} aria-label={t("detailLabel")}>
                <h2><bdi>{selected.patient}</bdi></h2>
                <div><span className={flagClass(selected)}>{flagLabel(selected)}</span></div>
                <div className={styles.big}>{selected.test}{selected.value ? `: ${selected.value}` : ""}</div>
                <div className={styles.sub}>{selected.sourceKind === "upload" ? t("fromUpload") : t("fromLab")} · {formatClinicDate(selected.releasedAt)} <bdi dir="ltr">{formatClinicTime(selected.releasedAt)}</bdi></div>
                {needsReadBack(selected) && countdown(selected.ackDueAt, now) && (
                  <div className={styles.clock} role="timer" aria-label={t("clockLabel")}>
                    {countdown(selected.ackDueAt, now)!.overdue ? t("overdue", { time: countdown(selected.ackDueAt, now)!.text }) : t("dueIn", { time: countdown(selected.ackDueAt, now)!.text })}
                  </div>
                )}
                {selected.messagedAt && <div className={styles.sub}>{t("messagedAt", { time: formatClinicTime(selected.messagedAt) })}</div>}
                {selected.addToNextVisit && <div className={styles.sub}>{t("onNextVisit")}</div>}

                {canAct && selected.status === "new" && (
                  <>
                    {needsReadBack(selected) && (
                      <label className={styles.field}>
                        <span>{t("readBack")}</span>
                        <textarea ref={readBackRef} value={readBack} maxLength={500} rows={2} onChange={(e) => setReadBack(e.target.value)} placeholder={t("readBackHint")} />
                      </label>
                    )}
                    <label className={styles.check}><input type="checkbox" checked={addNext} onChange={(e) => setAddNext(e.target.checked)} /> {t("addToNextVisit")}</label>
                    <div className={styles.actions}>
                      <button type="button" className={styles.btnPrimary} disabled={busy} onClick={() => void acknowledge(selected, readBack, addNext)}>
                        {needsReadBack(selected) ? t("acknowledge") : t("markReviewed")}{!needsReadBack(selected) && <kbd> R</kbd>}
                      </button>
                      <button type="button" className={styles.btn} disabled={busy} onClick={() => setMessaging((m) => !m)}>{t("messagePatient")}</button>
                    </div>
                  </>
                )}
                {canAct && selected.status !== "new" && (
                  <div className={styles.actions}>
                    <button type="button" className={styles.btn} disabled={busy} onClick={() => setMessaging((m) => !m)}>{t("messagePatient")}</button>
                  </div>
                )}

                {canAct && messaging && (
                  <Dialog title={t("messagePatient")} onClose={() => setMessaging(false)}>
                    <p className={styles.sub}>{t("messageNote")}</p>
                    <label className={styles.field}>
                      <span>{t("messageText")}</span>
                      <textarea value={text} maxLength={1000} rows={4} onChange={(e) => setText(e.target.value)} />
                    </label>
                    <label className={styles.field}>
                      <span>{t("messageLanguage")}</span>
                      <select value={lang} onChange={(e) => setLang(e.target.value)} style={{ minBlockSize: 44 }}>
                        {LANGS.map(([code, label]) => <option key={code} value={code}>{code === "" ? t("languageDefault") : label}</option>)}
                      </select>
                    </label>
                    <div className={styles.actions}>
                      <button type="button" className={styles.btnPrimary} disabled={busy} onClick={() => void send(selected)}>{t("send")}</button>
                      <button type="button" className={styles.btn} onClick={() => setMessaging(false)}>{t("cancel")}</button>
                    </div>
                  </Dialog>
                )}
              </section>
            )}
          </div>
        )}
    </main>
  );
}
