"use client";

import { useEffect, useMemo, useState } from "react";
import { patientApi, PatientApiError, type ExportLink, type ReportLink } from "../lib/patientApi";
import { formatWhen, makeT } from "./util";
import styles from "./linkflow.module.css";

type Phase = "loading" | "expired" | "error" | "ask" | "enter" | "done";

/** ADM-015: the owner's data export link. Each download needs a code sent to the clinic owner's mobile; the file is handed to the
 * browser as a download and never kept in storage. ADM-051 (kind "report"): a scheduled report's link, same flow; the code goes to
 * the recipient (staff WhatsApp or the external email) and the file is a PDF or an Excel workbook. */
export default function ExportDownload({ token, messages, locale, kind = "export" }: { token: string | null; messages: Record<string, string>; locale: string; kind?: "export" | "report" }) {
  const t = useMemo(() => makeT(messages), [messages]);
  const api = useMemo(() => patientApi(), []);
  const [phase, setPhase] = useState<Phase>(token ? "loading" : "expired");
  const [link, setLink] = useState<(ExportLink & Partial<ReportLink>) | null>(null);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!token) return;
    let live = true;
    (kind === "report" ? api.reportLink(token) : api.exportLink(token)).then((l) => { if (live) { setLink(l); setPhase("ask"); } })
      .catch((e) => { if (live) setPhase(e instanceof PatientApiError && e.failure === "expired" ? "expired" : "error"); });
    return () => { live = false; };
  }, [api, token, kind]);

  async function run(fn: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try { await fn(); } catch (e) {
      const f = e instanceof PatientApiError ? e.failure : "network";
      if (f === "expired") setPhase("expired");
      else setError(f === "wrong_code" ? t("otpWrong") : f === "too_many" ? t("otpTooMany") : t("errorHint"));
    } finally { setBusy(false); }
  }

  // The code is sent only on a tap: a link preview opening the page must not send an OTP.
  const send = () => run(async () => { await (kind === "report" ? api.reportOtp(token!) : api.exportOtp(token!)); setCode(""); setPhase("enter"); });
  const download = (e: React.FormEvent) => {
    e.preventDefault();
    void run(async () => {
      const blob = await (kind === "report" ? api.reportDownload(token!, code) : api.exportDownload(token!, code));
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = kind === "report" ? `nabd-report.${link?.format ?? "pdf"}` : "nabd-export.zip";
      a.click();
      URL.revokeObjectURL(url);
      setPhase("done");
    });
  };

  return (
    <main className={styles.page} aria-busy={phase === "loading"}>
      <header className={styles.bar}><p className={styles.clinic}>{link?.clinicName ?? t("title")}</p></header>
      {phase === "loading" && <div className={styles.skel} role="status" aria-label={t("loading")} />}
      {phase === "expired" && (
        <section className={styles.card}>
          <h1 className={styles.h1}>{t("expiredTitle")}</h1>
          <p className={styles.muted}>{t("expiredHint")}</p>
        </section>
      )}
      {phase === "error" && (
        <section className={styles.card} role="alert">
          <h1 className={styles.h1}>{t("errorTitle")}</h1>
          <p className={styles.muted}>{t("errorHint")}</p>
          <button type="button" className={styles.btn} onClick={() => window.location.reload()}>{t("retry")}</button>
        </section>
      )}
      {(phase === "ask" || phase === "enter") && link && (
        <section className={styles.card}>
          <h1 className={styles.h1}>{t(kind === "report" ? "reportTitle" : "exportTitle")}</h1>
          <p className={styles.muted}>{t(kind === "report" ? "reportIntro" : "exportIntro", { date: formatWhen(link.expiresAt, locale, { time: true }), left: String(link.downloadsLeft) })}</p>
          {phase === "ask" ? (
            <button type="button" className={styles.btn} disabled={busy} onClick={() => void send()}>{t("otpSend")}</button>
          ) : (
            <form className={styles.actions} onSubmit={download}>
              <p className={styles.ok} role="status">{t("otpSent")}</p>
              <div className={styles.field}>
                <label htmlFor="otp">{t("otpLabel")}</label>
                <input id="otp" className={styles.input} inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={6} dir="ltr"
                  value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} required />
              </div>
              <button type="submit" className={styles.btn} disabled={busy || code.length !== 6}>{t(kind === "report" ? "reportDownload" : "exportDownload")}</button>
              <button type="button" className={styles.btnGhost} disabled={busy} onClick={() => void send()}>{t("otpResend")}</button>
            </form>
          )}
          {error && <p className={styles.alert} role="alert">{error}</p>}
        </section>
      )}
      {phase === "done" && (
        <section className={styles.card}>
          <p className={styles.ok} role="status">{t(kind === "report" ? "reportDone" : "exportDone")}</p>
          {kind === "export" && <p className={styles.muted}>{t("exportChecksum")}</p>}
        </section>
      )}
    </main>
  );
}
