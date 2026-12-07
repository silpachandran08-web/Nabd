"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { patientApi, PatientApiError } from "../lib/patientApi";
import { constraintsFor, pollMs, safeJoinUrl, type TeleSession } from "../lib/teleJoin";
import { formatWhen, makeT } from "./util";
import styles from "./linkflow.module.css";

type Phase = { kind: "loading" } | { kind: "ok"; s: TeleSession } | { kind: "expired" } | { kind: "tooMany" } | { kind: "error" };

/** CLN-059: the page behind the WhatsApp link. It shows the doctor's name and registration number and the start, asks for a device
 * check, and only then offers the 10-minute join link (the server gives it from 10 minutes before the start, once the doctor has begun).
 * Nothing about the patient or the visit's reason is on this page. */
export default function TeleJoinView({ token, messages, locale }: { token: string | null; messages: Record<string, string>; locale: string }) {
  const t = useMemo(() => makeT(messages), [messages]);
  const api = useMemo(() => patientApi(), []);
  const [phase, setPhase] = useState<Phase>(token ? { kind: "loading" } : { kind: "expired" });
  const [deviceError, setDeviceError] = useState(false);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    if (!token) return;
    try { setPhase({ kind: "ok", s: await api.teleSession(token) }); }
    catch (e) {
      const f = e instanceof PatientApiError ? e.failure : "network";
      setPhase(f === "expired" ? { kind: "expired" } : f === "too_many" ? { kind: "tooMany" } : { kind: "error" });
    }
  }, [api, token]);

  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const state = phase.kind === "ok" ? phase.s.state : null;
  useEffect(() => {
    const ms = state ? pollMs(state) : null;
    if (!ms) return;
    const id = setInterval(() => void load(), ms);
    return () => clearInterval(id);
  }, [state, load]);

  async function checkDevices(s: TeleSession) {
    if (!token || busy) return;
    setBusy(true); setDeviceError(false);
    try {
      const stream = await navigator.mediaDevices.getUserMedia(constraintsFor(s.modality)); // tested here only; the stream is stopped at once
      stream.getTracks().forEach((tr) => tr.stop());
      await api.teleDeviceCheck(token);
      await load();
    } catch { setDeviceError(true); } finally { setBusy(false); }
  }

  const retry = <button type="button" className={styles.btn} onClick={() => window.location.reload()}>{t("retry")}</button>;
  return (
    <main className={styles.page} aria-busy={phase.kind === "loading"}>
      <header className={styles.bar}><p className={styles.clinic}>{t("tjTitle")}</p></header>
      {phase.kind === "loading" && <div className={styles.skel} role="status" aria-label={t("loading")} />}
      {phase.kind === "ok" && (
        <section className={styles.card}>
          <dl className={styles.dl}>
            <dt>{t("rxDoctor")}</dt><dd><bdi>{phase.s.doctor.name ?? "-"}</bdi></dd>
            {phase.s.doctor.registrationNo && <><dt>{t("rxRegNo")}</dt><dd dir="ltr">{phase.s.doctor.registrationNo}</dd></>}
            {phase.s.startsAt && <><dt>{t("tjStarts")}</dt><dd>{formatWhen(phase.s.startsAt, locale, { time: true })}</dd></>}
          </dl>
          {phase.s.state === "too_early" && <p className={styles.muted} role="status">{t("tjTooEarly")}</p>}
          {phase.s.state === "waiting_for_doctor" && <p className={styles.muted} role="status">{t("tjWaiting")}</p>}
          {phase.s.state === "device_check" && (
            <>
              <p className={styles.muted}>{t("tjDeviceIntro")}</p>
              {deviceError && <p className={styles.warn} role="alert">{t("tjDeviceFail")}</p>}
              <button type="button" className={styles.btn} disabled={busy} onClick={() => void checkDevices(phase.s)}>{t("tjDeviceBtn")}</button>
            </>
          )}
          {phase.s.state === "ready" && (safeJoinUrl(phase.s.joinUrl)
            ? <a className={styles.btn} href={safeJoinUrl(phase.s.joinUrl)!} rel="noopener noreferrer">{t("tjJoin")}</a>
            : <p className={styles.warn} role="alert">{t("errorTitle")}</p>)}
          {phase.s.state === "ended" && <p className={styles.muted} role="status">{t("tjEnded")}</p>}
        </section>
      )}
      {phase.kind === "expired" && (
        <section className={styles.card} role="alert"><h1 className={styles.h1}>{t("tjExpiredTitle")}</h1><p className={styles.muted}>{t("tjExpiredHint")}</p></section>
      )}
      {(phase.kind === "tooMany" || phase.kind === "error") && (
        <section className={styles.card} role="alert"><h1 className={styles.h1}>{t("errorTitle")}</h1>{retry}</section>
      )}
    </main>
  );
}
