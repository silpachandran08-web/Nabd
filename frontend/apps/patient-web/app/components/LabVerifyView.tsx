"use client";

import { useEffect, useMemo, useState } from "react";
import { patientApi, PatientApiError } from "../lib/patientApi";
import type { LabVerification } from "../lib/labVerify";
import { formatWhen, makeT } from "./util";
import styles from "./linkflow.module.css";

type Phase = { kind: "loading" } | { kind: "ok"; v: LabVerification } | { kind: "unknown" } | { kind: "error"; tooMany: boolean };

/** PHL-049: the page a scanned lab report QR opens on any phone. It says the report is genuine, its version and whether a newer one
 * replaced it. Never the patient, the tests or the values. */
export default function LabVerifyView({ code, messages, locale }: { code: string | null; messages: Record<string, string>; locale: string }) {
  const t = useMemo(() => makeT(messages), [messages]);
  const api = useMemo(() => patientApi(), []);
  const [phase, setPhase] = useState<Phase>(code ? { kind: "loading" } : { kind: "unknown" });

  useEffect(() => {
    if (!code) return;
    let live = true;
    api.labVerify(code).then((v) => { if (live) setPhase({ kind: "ok", v }); }, (e) => {
      if (!live) return;
      const f = e instanceof PatientApiError ? e.failure : "network";
      setPhase(f === "network" || f === "too_many" ? { kind: "error", tooMany: f === "too_many" } : { kind: "unknown" });
    });
    return () => { live = false; };
  }, [api, code]);

  return (
    <main className={styles.page} aria-busy={phase.kind === "loading"}>
      <header className={styles.bar}><p className={styles.clinic}>{t("lvTitle")}</p></header>
      {phase.kind === "loading" && <div className={styles.skel} role="status" aria-label={t("loading")} />}
      {phase.kind === "ok" && (
        <section className={styles.card}>
          <p className={styles[phase.v.superseded ? "warn" : "ok"]} role="status" data-status={phase.v.superseded ? "superseded" : "current"}>
            {phase.v.superseded ? t("lvSuperseded", { n: String(phase.v.latestVersion) }) : t("lvGenuine", { clinic: phase.v.clinicName })}
          </p>
          <dl className={styles.dl}>
            <dt>{t("lvClinic")}</dt><dd><bdi>{phase.v.clinicName}</bdi></dd>
            <dt>{t("lvVersion")}</dt><dd dir="ltr">{phase.v.version}</dd>
            <dt>{t("lvIssued")}</dt><dd>{formatWhen(phase.v.issuedAt, locale)}</dd>
            <dt>{t("lvHash")}</dt><dd dir="ltr" className={styles.wrapAny}>{phase.v.pdfSha256}</dd>
          </dl>
          {!phase.v.superseded && <p className={styles.muted}>{t("lvCurrent")}</p>}
          <p className={styles.muted}>{t("lvPrivacy")}</p>
        </section>
      )}
      {phase.kind === "unknown" && (
        <section className={styles.card} role="alert">
          <h1 className={styles.h1}>{t("lvUnknownTitle")}</h1>
          <p className={styles.muted}>{t("lvUnknownHint")}</p>
        </section>
      )}
      {phase.kind === "error" && (
        <section className={styles.card} role="alert">
          <h1 className={styles.h1}>{t("errorTitle")}</h1>
          <p className={styles.muted}>{phase.tooMany ? t("rxTooMany") : t("errorHint")}</p>
          <button type="button" className={styles.btn} onClick={() => window.location.reload()}>{t("retry")}</button>
        </section>
      )}
    </main>
  );
}
