"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import Link from "next/link";
import { useTranslations } from "next-intl";
import StatusPill from "../ui/StatusPill";
import Dialog from "../ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, reasonText, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import styles from "../../(clinic)/setup/setup.module.css";
import {
  canAcknowledge, CATEGORIES, DESK_CHANNELS, draftProblem, dueState, emptyDraft, isOpen, levelLabel, MAX_TEXT, nextLevels, queueQuery, STATUSES, toRequest,
  type ComplaintPage, type Detail, type Draft,
} from "./complaints";

// COM-058 (owner.growth, Feedback tab): every complaint in one queue with its level, deadline and owner, and the grievance overlay with the timeline.
// The queue and the overlay are read with inbox:view; every step (log, acknowledge, escalate, resolve) exists only with inbox:edit.
export default function ComplaintsPanel() {
  const t = useTranslations("shell.complaints");
  const canEdit = can("inbox:edit");
  const [page, setPage] = useState<ComplaintPage | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState("open");
  const [level, setLevel] = useState("");
  const [open, setOpen] = useState<string | null>(null);
  const [logging, setLogging] = useState(false);
  const [more, setMore] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try { setPage(await api.get<ComplaintPage>(`/complaints${queueQuery(status, level, null)}`)); } catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [status, level, t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function loadMore() {
    if (!page?.nextCursor || more) return;
    setMore(true);
    try {
      const next = await api.get<ComplaintPage>(`/complaints${queueQuery(status, level, page.nextCursor)}`);
      setPage({ items: [...page.items, ...next.items], nextCursor: next.nextCursor });
    } catch (e) { setError(errorText(e, t("loadFailed"))); } finally { setMore(false); }
  }

  const head = <h2 className={styles.cardTitle}>{t("title")}</h2>;
  if (error) return <div className={styles.card}>{head}<ErrorState message={error} onRetry={() => void load()} /></div>;
  if (page === null) return <div className={styles.card}>{head}<Skeleton rows={4} label={t("loading")} /></div>;
  const now = new Date();

  return (
    <div className={styles.card} data-testid="complaints">
      {head}
      <p className={styles.hint}>{t("hint")}</p>
      <div className={styles.row}>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="cp-status">{t("status")}</label>
          <select id="cp-status" className={styles.select} value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">{t("all")}</option>
            {STATUSES.map((s) => <option key={s} value={s}>{t(`statuses.${s}`)}</option>)}
          </select>
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="cp-level">{t("level")}</label>
          <select id="cp-level" className={styles.select} value={level} onChange={(e) => setLevel(e.target.value)}>
            <option value="">{t("all")}</option>
            {[1, 2, 3].map((l) => <option key={l} value={String(l)}>{levelLabel(l)}</option>)}
          </select>
        </div>
      </div>
      {canEdit && !logging && <button type="button" className={styles.btnPrimary} style={{ minBlockSize: 44 }} onClick={() => setLogging(true)}>{t("log")}</button>}
      {canEdit && logging && <LogForm onDone={(ok) => { setLogging(false); if (ok) void load(); }} />}
      {page.items.length === 0 ? <EmptyState title={t("empty")} hint={t("emptyHint")} /> : (
        <div style={{ overflowX: "auto" }}>
          <table className={styles.table}>
            <thead><tr>
              <th scope="col">{t("ref")}</th><th scope="col">{t("category")}</th><th scope="col">{t("level")}</th><th scope="col">{t("status")}</th>
              <th scope="col">{t("due")}</th><th scope="col">{t("owner")}</th><th scope="col">{t("actions")}</th>
            </tr></thead>
            <tbody>
              {page.items.map((c) => {
                const due = dueState(c, now);
                return (
                  <tr key={c.id} data-testid="complaint-row">
                    <td>{c.complaintRef}{c.privacy && <> <StatusPill tone="info" label={t("privacy")} /></>}</td>
                    <td>{t(`categories.${c.category}`)}</td>
                    <td>{levelLabel(c.level)}</td>
                    <td>{t(`statuses.${c.status}`)}</td>
                    <td>{due === "closed" ? "—" : <>{new Date(c.slaDueAt).toLocaleString()} <StatusPill tone={due === "overdue" ? "danger" : due === "soon" ? "warn" : "ok"} label={t(`due_${due}`)} /></>}</td>
                    <td>{c.assignedStaffName ?? t("unassigned")}</td>
                    <td><button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => setOpen(c.id)}>{t("open")}</button></td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
      {page.nextCursor && <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} disabled={more} onClick={() => void loadMore()}>{t("more")}</button>}
      {open && <Overlay id={open} canEdit={canEdit} onClose={() => setOpen(null)} onChanged={() => void load()} />}
    </div>
  );
}

/** The desk logs a complaint (no patient: a walk-in or caller who gave no details is not asked for any; the patient picker comes with the patient search). */
function LogForm({ onDone }: { onDone: (saved: boolean) => void }) {
  const t = useTranslations("shell.complaints");
  const [d, setD] = useState<Draft>(emptyDraft);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const key = useRef<string | null>(null); // one Idempotency-Key per attempt, kept until it succeeds
  const problem = draftProblem(d);
  const edit = (p: Partial<Draft>) => { setD({ ...d, ...p }); setMsg(null); key.current = null; };
  async function save() {
    if (problem || busy) return;
    setBusy(true); setMsg(null);
    key.current ??= crypto.randomUUID();
    try { await api.post("/complaints", toRequest(d), { idempotencyKey: key.current }); key.current = null; onDone(true); }
    catch (e) { setMsg(reasonText(e, t("saveFailed"))); } finally { setBusy(false); }
  }
  return (
    <form onSubmit={(e) => { e.preventDefault(); void save(); }} aria-label={t("log")}>
      <div className={styles.row}>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="cp-cat">{t("category")}</label>
          <select id="cp-cat" className={styles.select} value={d.category} onChange={(e) => edit({ category: e.target.value })}>
            <option value="">{t("choose")}</option>
            {CATEGORIES.map((c) => <option key={c} value={c}>{t(`categories.${c}`)}</option>)}
          </select>
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="cp-chan">{t("channel")}</label>
          <select id="cp-chan" className={styles.select} value={d.channel} onChange={(e) => edit({ channel: e.target.value })}>
            <option value="">{t("choose")}</option>
            {DESK_CHANNELS.map((c) => <option key={c} value={c}>{t(`channels.${c}`)}</option>)}
          </select>
        </div>
      </div>
      <div className={styles.field}>
        <label className={styles.label} htmlFor="cp-desc">{t("description")}</label>
        <textarea id="cp-desc" className={styles.input} rows={3} maxLength={MAX_TEXT} value={d.description} onChange={(e) => edit({ description: e.target.value })} />
      </div>
      {msg && <div className={styles.hint} role="alert">{msg}</div>}
      <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || problem !== null}>{t("save")}</button>{" "}
      <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => onDone(false)}>{t("cancel")}</button>
    </form>
  );
}

/** The grievance overlay: the complaint, its legal limit, the privacy-queue link and the timeline of every step with actor and time; the steps exist only with inbox:edit. */
function Overlay({ id, canEdit, onClose, onChanged }: { id: string; canEdit: boolean; onClose: () => void; onChanged: () => void }) {
  const t = useTranslations("shell.complaints");
  const [detail, setDetail] = useState<Detail | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [mode, setMode] = useState<"escalate" | "resolve" | null>(null);
  const [toLevel, setToLevel] = useState(2);
  const [note, setNote] = useState("");
  const [notify, setNotify] = useState(false);
  const key = useRef<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try { setDetail(await api.get<Detail>(`/complaints/${id}`)); } catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [id, t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function act(path: string, body: unknown) {
    if (busy) return;
    setBusy(true); setMsg(null);
    key.current ??= crypto.randomUUID();
    try { await api.post(`/complaints/${id}/${path}`, body, { idempotencyKey: key.current }); key.current = null; setMode(null); setNote(""); await load(); onChanged(); }
    catch (e) { setMsg(reasonText(e, t("stepFailed"))); } finally { setBusy(false); }
  }

  const c = detail?.item;
  const levels = c ? nextLevels(c.level) : [];
  return (
    <Dialog title={c ? `${t("overlayTitle")} ${c.complaintRef}` : t("overlayTitle")} onClose={onClose} size="lg">
      <div data-testid="complaint-overlay">
        {error ? <ErrorState message={error} onRetry={() => void load()} /> : !detail || !c ? <Skeleton rows={4} label={t("loading")} /> : (
          <>
            <p className={styles.hint}>{t(`categories.${c.category}`)} · {t(`channels.${c.channel}`)} · {levelLabel(c.level)} · {t(`statuses.${c.status}`)}</p>
            {c.statutoryDueAt && <p className={styles.hint} role="note" data-testid="statutory">{t("statutory", { date: new Date(c.statutoryDueAt).toLocaleDateString() })}</p>}
            {!c.statutoryDueAt && c.privacy && <p className={styles.hint} role="note">{t("statutoryNone")}</p>}
            {c.privacy && <p className={styles.hint}><Link href="/compliance">{t("privacyQueue")}</Link></p>}
            {detail.description ? <blockquote style={{ margin: "0 0 var(--nb-space-12)" }}>{detail.description}</blockquote> : <p className={styles.hint}>{t("noDescription")}</p>}
            <h3 style={{ fontSize: 14, margin: "0 0 var(--nb-space-8)" }}>{t("timeline")}</h3>
            <ol style={{ paddingInlineStart: "var(--nb-space-16)", margin: "0 0 var(--nb-space-16)" }} data-testid="timeline">
              {detail.timeline.map((s, i) => (
                <li key={i}>{t(`steps.${s.kind}`)} · {s.actorType === "staff" ? (s.actorName ?? t("actor.staff")) : t(`actor.${s.actorType}`)} · {new Date(s.at).toLocaleString()}{s.note ? <div className={styles.hint}>{s.note}</div> : null}</li>
              ))}
            </ol>
            {msg && <div className={styles.hint} role="alert">{msg}</div>}
            {canEdit && isOpen(c.status) && mode === null && (
              <div style={{ display: "flex", gap: "var(--nb-space-8)", flexWrap: "wrap" }}>
                {canAcknowledge(c) && <button type="button" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy} onClick={() => void act("acknowledge", {})}>{t("acknowledge")}</button>}
                {levels.length > 0 && <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => { setMode("escalate"); setToLevel(levels[0]); key.current = null; }}>{t("escalate")}</button>}
                <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => { setMode("resolve"); key.current = null; }}>{t("resolve")}</button>
              </div>
            )}
            {canEdit && mode === "escalate" && (
              <form onSubmit={(e) => { e.preventDefault(); if (note.trim()) void act("escalate", { toLevel, reason: note.trim() }); }}>
                <div className={styles.field}>
                  <label className={styles.label} htmlFor="cp-to">{t("toLevel")}</label>
                  <select id="cp-to" className={styles.select} value={toLevel} onChange={(e) => setToLevel(Number(e.target.value))}>{levels.map((l) => <option key={l} value={l}>{levelLabel(l)}</option>)}</select>
                </div>
                <div className={styles.field}>
                  <label className={styles.label} htmlFor="cp-reason">{t("reason")}</label>
                  <textarea id="cp-reason" className={styles.input} rows={2} maxLength={500} value={note} onChange={(e) => { setNote(e.target.value); key.current = null; }} />
                </div>
                <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || !note.trim()}>{t("escalate")}</button>{" "}
                <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => setMode(null)}>{t("cancel")}</button>
              </form>
            )}
            {canEdit && mode === "resolve" && (
              <form onSubmit={(e) => { e.preventDefault(); if (note.trim()) void act("resolve", { resolutionNote: note.trim(), notifyPatient: notify && c.patientId !== null }); }}>
                <div className={styles.field}>
                  <label className={styles.label} htmlFor="cp-note">{t("resolutionNote")}</label>
                  <textarea id="cp-note" className={styles.input} rows={3} maxLength={MAX_TEXT} value={note} onChange={(e) => { setNote(e.target.value); key.current = null; }} />
                </div>
                {c.patientId !== null && (
                  <label style={{ display: "flex", gap: "var(--nb-space-8)", alignItems: "center", minBlockSize: 44 }}>
                    <input type="checkbox" checked={notify} onChange={(e) => setNotify(e.target.checked)} /> {t("notifyPatient")}
                  </label>
                )}
                <button type="submit" className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || !note.trim()}>{t("resolve")}</button>{" "}
                <button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => setMode(null)}>{t("cancel")}</button>
              </form>
            )}
          </>
        )}
        <div style={{ marginBlockStart: "var(--nb-space-16)" }}><button type="button" className={styles.btn} style={{ minBlockSize: 44 }} onClick={onClose}>{t("close")}</button></div>
      </div>
    </Dialog>
  );
}
