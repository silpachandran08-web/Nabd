"use client";

import { useRef, useState } from "react";
import { findApi, FindApiError, type BookResult, type Member } from "../lib/findApi";
import { formatWhen, makeT, newKey } from "./util";
import type { FindMessages } from "../lib/findMessages";
import styles from "./linkflow.module.css";

type Step = "slot" | "phone" | "code" | "who" | "done";

/** ACC-050: slot, phone, code, booking in one page. The session and phone stay in state; the Idempotency-Key makes a retry safe. */
export default function BookDoctor({ slug, doctorId, doctorName, timeZone, messages, locale, today }: {
  slug: string; doctorId: string; doctorName: string; timeZone: string; messages: FindMessages; locale: string; today: string;
}) {
  const t = makeT(messages);
  const api = findApi();
  const key = useRef(newKey());
  const [step, setStep] = useState<Step>("slot");
  const [date, setDate] = useState(today);
  const [slots, setSlots] = useState<string[] | null>(null);
  const [slot, setSlot] = useState<string | null>(null);
  const [phone, setPhone] = useState("");
  const [challenge, setChallenge] = useState("");
  const [code, setCode] = useState("");
  const [session, setSession] = useState("");
  const [members, setMembers] = useState<Member[]>([]);
  const [result, setResult] = useState<BookResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function run(fn: () => Promise<void>) {
    setBusy(true); setError(null);
    try { await fn(); } catch (e) {
      const f = e instanceof FindApiError ? e.failure : "network";
      setError(f === "wrong_code" ? t("bookWrongCode") : f === "rate_limited" ? t("bookTooMany") : f === "slot_taken" ? t("bookSlotTaken") : f === "not_registered" ? t("bookNotRegistered") : t("bookError"));
      if (f === "slot_taken") { setStep("slot"); setSlot(null); setSlots(null); }
    } finally { setBusy(false); }
  }

  const loadSlots = (d: string) => { setDate(d); setSlot(null); setSlots(null); void run(async () => setSlots((await api.slots(slug, doctorId, d)).slots)); };
  const book = (s: string, forPatientRef?: string) => run(async () => { setResult(await api.book({ siteSlug: slug, doctorId, slotStart: slot as string, forPatientRef }, s, key.current)); setStep("done"); });

  return (
    <section className={styles.card}>
      <h1 className={styles.h1}>{t("bookTitle", { doctor: doctorName })}</h1>
      {error ? <p className={styles.alert} role="alert">{error}</p> : null}
      {step === "slot" ? (
        <div className={styles.actions}>
          <div className={styles.field}>
            <label htmlFor="bk-date">{t("bookDate")}</label>
            <input id="bk-date" type="date" className={styles.textInput} min={today} value={date} onChange={(e) => e.target.value && loadSlots(e.target.value)} />
          </div>
          {slots === null && !busy ? <button type="button" className={styles.btnGhost} onClick={() => loadSlots(date)}>{t("bookSlots")}</button> : null}
          {busy && slots === null ? <div className={styles.skel} role="status" /> : null}
          {slots && slots.length === 0 ? <p className={styles.muted}>{t("bookNoSlots")}</p> : null}
          {slots && slots.length > 0 ? (
            <ul className={styles.slots} aria-label={t("bookSlots")}>
              {slots.map((s) => <li key={s}><button type="button" className={styles.slotBtn} aria-pressed={slot === s} onClick={() => setSlot(s)}>{formatWhen(s, locale, { time: true, timeZone })}</button></li>)}
            </ul>
          ) : null}
          {slot ? <button type="button" className={styles.btn} onClick={() => setStep("phone")}>{t("bookConfirm")}</button> : null}
        </div>
      ) : null}
      {step === "phone" ? (
        <form className={styles.actions} onSubmit={(e) => { e.preventDefault(); void run(async () => { setChallenge((await api.requestOtp(slug, phone)).challengeId); setCode(""); setStep("code"); }); }}>
          <div className={styles.field}>
            <label htmlFor="bk-phone">{t("bookPhone")}</label>
            <input id="bk-phone" className={styles.textInput} type="tel" inputMode="tel" autoComplete="tel" dir="ltr" value={phone} onChange={(e) => setPhone(e.target.value)} required />
          </div>
          <button type="submit" className={styles.btn} disabled={busy}>{t("bookSendCode")}</button>
        </form>
      ) : null}
      {step === "code" ? (
        <form className={styles.actions} onSubmit={(e) => {
          e.preventDefault();
          void run(async () => {
            const s = (await api.verifyOtp(slug, challenge, code)).session;
            setSession(s);
            const m = (await api.members(slug, s)).members;
            if (m.length > 1) { setMembers(m); setStep("who"); } else await book(s, m[0]?.patientRef);
          });
        }}>
          <div className={styles.field}>
            <label htmlFor="bk-code">{t("bookCode")}</label>
            <input id="bk-code" className={styles.input} inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={6} dir="ltr" value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} required />
          </div>
          <button type="submit" className={styles.btn} disabled={busy || code.length !== 6}>{t("bookConfirm")}</button>
        </form>
      ) : null}
      {step === "who" ? (
        <div className={styles.actions} role="group" aria-label={t("bookWho")}>
          <p className={styles.muted}>{t("bookWho")}</p>
          {members.map((m) => <button key={m.patientRef} type="button" className={styles.btnGhost} disabled={busy} onClick={() => void book(session, m.patientRef)}>{m.firstName}</button>)}
        </div>
      ) : null}
      {step === "done" && result ? (
        <div className={styles.actions} role="status">
          <p className={styles.ok}>{result.status === "confirmed" ? t("bookDoneConfirmed") : t("bookDonePending")}</p>
          {result.deposit && /^https:\/\//.test(result.deposit.url) ? <a className={styles.btn} href={result.deposit.url} rel="noopener noreferrer">{t("bookDeposit")}</a> : null}
        </div>
      ) : null}
    </section>
  );
}
