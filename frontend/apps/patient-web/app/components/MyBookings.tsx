"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { followQueue, meApi, MeError, type MyBooking, type MyQueueEntry, type ReasonCode } from "../lib/meApi";
import { formatWhen, makeT, newKey } from "./util";
import styles from "./linkflow.module.css";

type Phase = "phone" | "code" | "list";

/** ACC-048: sign in with the phone, see and manage the household's bookings and follow the queue. The session lives in state only. */
export default function MyBookings({ slug, clinic, timeZone, messages, locale }: { slug: string; clinic: string; timeZone: string; messages: Record<string, string>; locale: string }) {
  const t = useMemo(() => makeT(messages), [messages]);
  const api = useMemo(() => meApi(), []);
  const [phase, setPhase] = useState<Phase>("phone");
  const [phone, setPhone] = useState("");
  const [code, setCode] = useState("");
  const [challenge, setChallenge] = useState("");
  const [session, setSession] = useState("");
  const [scope, setScope] = useState<"upcoming" | "past">("upcoming");
  const [items, setItems] = useState<MyBooking[] | null>(null);
  const [queue, setQueue] = useState<MyQueueEntry[] | null>(null);
  const [live, setLive] = useState(true);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ kind: "ok" | "alert"; text: string } | null>(null);
  const [acting, setActing] = useState<{ b: MyBooking; mode: "move" | "cancel" } | null>(null);

  const fail = useCallback((e: unknown) => {
    const f = e instanceof MeError ? e.failure : "network";
    if (f === "unauthenticated") { setSession(""); setPhase("phone"); setMessage({ kind: "alert", text: t("meSessionEnded") }); return; }
    setMessage({ kind: "alert", text: f === "wrong_code" ? t("meCodeWrong") : f === "too_many" ? t("meTooMany") : f === "slot_taken" ? t("meSlotTaken")
      : f === "inside_window" ? t("meInsideWindow") : t("meActionError") });
  }, [t]);

  const [tick, setTick] = useState(0); // bumped after a move or cancel to reload the list
  useEffect(() => {
    if (phase !== "list" || !session) return;
    let live = true;
    api.bookings(session, scope).then((r) => { if (live) setItems(r.items); }).catch((e) => {
      if (!live) return;
      if (e instanceof MeError && e.failure === "unauthenticated") fail(e); else { setItems([]); setMessage({ kind: "alert", text: t("meLoadError") }); }
    });
    return () => { live = false; };
  }, [api, phase, session, scope, tick, fail, t]);
  useEffect(() => (phase === "list" && session ? followQueue(session, setQueue, setLive) : undefined), [phase, session]);

  async function run(fn: () => Promise<void>) {
    setBusy(true); setMessage(null);
    try { await fn(); } catch (e) { fail(e); } finally { setBusy(false); }
  }
  const send = (e?: React.FormEvent) => { e?.preventDefault(); void run(async () => { setChallenge((await api.requestOtp(slug, phone)).challengeId); setCode(""); setPhase("code"); }); };
  const verify = (e: React.FormEvent) => { e.preventDefault(); void run(async () => { setSession((await api.verifyOtp(slug, challenge, code)).session); setPhase("list"); }); };
  const signOut = () => { setSession(""); setItems(null); setQueue(null); setPhone(""); setPhase("phone"); };
  const done = (text: string) => { setActing(null); setMessage({ kind: "ok", text }); setTick((n) => n + 1); };

  return (
    <main className={styles.page} aria-busy={busy}>
      <section className={styles.card}>
        <h1 className={styles.h1}>{t("meTitle")}</h1>
        <p className={styles.muted}>{clinic}</p>
        {message && <p className={message.kind === "ok" ? styles.ok : styles.alert} role={message.kind === "ok" ? "status" : "alert"}>{message.text}</p>}
        {phase === "phone" && (
          <form className={styles.actions} onSubmit={send}>
            <p className={styles.muted}>{t("mePhoneHint", { clinic })}</p>
            <div className={styles.field}><label htmlFor="me-phone">{t("mePhoneLabel")}</label>
              <input id="me-phone" className={styles.input} type="tel" inputMode="tel" autoComplete="tel" dir="ltr" value={phone} onChange={(e) => setPhone(e.target.value)} required /></div>
            <button type="submit" className={styles.btn} disabled={busy || phone.replace(/\D/g, "").length < 8}>{t("meSend")}</button>
          </form>
        )}
        {phase === "code" && (
          <form className={styles.actions} onSubmit={verify}>
            <div className={styles.field}><label htmlFor="me-code">{t("meCodeLabel")}</label>
              <input id="me-code" className={styles.input} inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={6} dir="ltr" value={code}
                onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} required /></div>
            <button type="submit" className={styles.btn} disabled={busy || code.length !== 6}>{t("meVerify")}</button>
            <button type="button" className={styles.btnGhost} disabled={busy} onClick={() => send()}>{t("meSend")}</button>
          </form>
        )}
        {phase === "list" && <button type="button" className={styles.btnGhost} onClick={signOut}>{t("meSignOut")}</button>}
      </section>

      {phase === "list" && (
        <>
          <section className={styles.card} aria-live="polite">
            <h2 className={styles.h1}>{t("meLive")}</h2>
            {queue === null ? <p className={styles.muted}>{t("meLiveWaiting")}</p> : queue.length === 0 ? <p className={styles.muted}>{t("meLiveWaiting")}</p> : (
              <ul className={styles.chips}>{queue.map((q) => (
                <li key={q.appointmentRef}>{[q.position != null ? `#${q.position}` : null, q.rangeLabel].filter(Boolean).join(" · ")}</li>
              ))}</ul>
            )}
            {!live && <p className={styles.warn} role="status">{t("meLiveLost")}</p>}
          </section>

          <section className={styles.card}>
            <div className={styles.actions}>
              <button type="button" className={scope === "upcoming" ? styles.btn : styles.btnGhost} aria-pressed={scope === "upcoming"} onClick={() => { setItems(null); setScope("upcoming"); }}>{t("meUpcoming")}</button>
              <button type="button" className={scope === "past" ? styles.btn : styles.btnGhost} aria-pressed={scope === "past"} onClick={() => { setItems(null); setScope("past"); }}>{t("mePast")}</button>
            </div>
            {items === null ? <div className={styles.skel} role="status" aria-label={t("loading")} /> : items.length === 0 ? (
              <p className={styles.muted}>{t(scope === "upcoming" ? "meEmptyUpcoming" : "meEmptyPast")}</p>
            ) : items.map((b) => (
              <article key={b.appointmentRef} className={styles.actions}>
                <dl className={styles.dl}>
                  <div><dt>{formatWhen(b.startTime, locale, { time: true, timeZone })}</dt><dd>{t("meWith", { doctor: b.doctorName })}</dd></div>
                  <div><dt>{t("meFor", { name: b.firstName })}</dt><dd>{t(`meStatus_${b.status}`) === `meStatus_${b.status}` ? b.status : t(`meStatus_${b.status}`)}</dd></div>
                </dl>
                {scope === "upcoming" && b.status === "scheduled" && (
                  <div className={styles.actions}>
                    <button type="button" className={styles.btnGhost} onClick={() => setActing({ b, mode: "move" })}>{t("meReschedule")}</button>
                    <button type="button" className={styles.btnGhost} onClick={() => setActing({ b, mode: "cancel" })}>{t("meCancel")}</button>
                  </div>
                )}
                {acting?.b.appointmentRef === b.appointmentRef && acting.mode === "move" && (
                  <Move slug={slug} b={b} api={api} session={session} t={t} locale={locale} timeZone={timeZone} onDone={() => done(t("meMoved"))} onFail={fail} onBack={() => setActing(null)} />)}
                {acting?.b.appointmentRef === b.appointmentRef && acting.mode === "cancel" && (
                  <Cancel b={b} api={api} session={session} t={t} locale={locale} onDone={() => done(t("meCancelled"))} onFail={fail} onBack={() => setActing(null)} />)}
              </article>
            ))}
          </section>
        </>
      )}
    </main>
  );
}

type Api = ReturnType<typeof meApi>;
type T = ReturnType<typeof makeT>;

function Move({ slug, b, api, session, t, locale, timeZone, onDone, onFail, onBack }: { slug: string; b: MyBooking; api: Api; session: string; t: T; locale: string; timeZone: string;
  onDone: () => void; onFail: (e: unknown) => void; onBack: () => void }) {
  const [date, setDate] = useState("");
  const [slots, setSlots] = useState<string[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [key] = useState(newKey);
  useEffect(() => {
    if (!date) return;
    let live = true;
    api.slots(slug, b.doctorId, date).then((r) => { if (live) setSlots(r.slots); }).catch(() => { if (live) setSlots([]); });
    return () => { live = false; };
  }, [api, slug, b.doctorId, date]);
  const pick = async (s: string) => { setBusy(true); try { await api.reschedule(session, b.appointmentRef, s, `${key}-${s}`.slice(0, 64)); onDone(); } catch (e) { onFail(e); } finally { setBusy(false); } };
  return (
    <div className={styles.actions}>
      <div className={styles.field}><label htmlFor={`d-${b.appointmentRef}`}>{t("mePickDate")}</label>
        <input id={`d-${b.appointmentRef}`} type="date" className={styles.picker} value={date} onChange={(e) => { setDate(e.target.value); setSlots(null); }} /></div>
      {date && (slots === null ? <div className={styles.skel} role="status" aria-label={t("loading")} /> : slots.length === 0 ? <p className={styles.muted}>{t("meNoSlots")}</p> : (
        <>
          <p className={styles.muted}>{t("mePickTime")}</p>
          <div className={styles.chips}>{slots.map((s) => (
            <button key={s} type="button" className={styles.btnGhost} disabled={busy} onClick={() => void pick(s)}>{formatWhen(s, locale, { time: true, timeZone })}</button>
          ))}</div>
        </>
      ))}
      <button type="button" className={styles.btnGhost} onClick={onBack}>{t("meBack")}</button>
    </div>
  );
}

function Cancel({ b, api, session, t, locale, onDone, onFail, onBack }: { b: MyBooking; api: Api; session: string; t: T; locale: string; onDone: () => void; onFail: (e: unknown) => void; onBack: () => void }) {
  const [reasons, setReasons] = useState<ReasonCode[] | null>(null);
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [key] = useState(newKey);
  useEffect(() => { let live = true; api.reasons(session, locale).then((r) => { if (live) setReasons(r.items); }).catch((e) => { onFail(e); onBack(); }); return () => { live = false; }; }, [api, session, locale, onFail, onBack]);
  const go = async () => { setBusy(true); try { await api.cancel(session, b.appointmentRef, reason, key); onDone(); } catch (e) { onFail(e); } finally { setBusy(false); } };
  return (
    <div className={styles.actions}>
      {reasons === null ? <div className={styles.skel} role="status" aria-label={t("loading")} /> : (
        <div className={styles.field}><label htmlFor={`r-${b.appointmentRef}`}>{t("meReason")}</label>
          <select id={`r-${b.appointmentRef}`} className={styles.picker} value={reason} onChange={(e) => setReason(e.target.value)}>
            <option value="" />{reasons.map((r) => <option key={r.code} value={r.code}>{r.label}</option>)}
          </select></div>
      )}
      <button type="button" className={styles.btn} disabled={busy || !reason} onClick={() => void go()}>{t("meConfirmCancel")}</button>
      <button type="button" className={styles.btnGhost} onClick={onBack}>{t("meBack")}</button>
    </div>
  );
}
