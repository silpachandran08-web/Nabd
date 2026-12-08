"use client";

// PLG-UI: the three screens of /signup. They render the reducer state (lib/signup.ts) and report input; page.tsx sends the requests.
import { useState, type FormEvent } from "react";
import Link from "next/link";
import { useTranslations } from "next-intl";
import styles from "../login/login.module.css";
import own from "./signup.module.css";
import Captcha from "./Captcha";
import { EDITIONS, SIGNUP_SPECIALTIES, formErrors, otpValid, stageOf, type Edition, type SignupForm, type SignupSpecialty, type SignupState, type SignupStatus } from "../../lib/signup";
import { captchaConfigured } from "../../lib/signupSession";

export type DetailsSubmit = SignupForm & { captchaToken: string };

export function DetailsView({ s, onSubmit }: { s: SignupState; onSubmit: (f: DetailsSubmit) => void }) {
  const t = useTranslations("login.signup");
  const [edition, setEdition] = useState<Edition | "">("");
  const [clinicName, setClinicName] = useState("");
  const [specialty, setSpecialty] = useState<SignupSpecialty | "">("");
  const [mobile, setMobile] = useState("");
  const [consent, setConsent] = useState(false);
  const [captchaToken, setCaptchaToken] = useState("");
  const [tried, setTried] = useState(false);
  const form: SignupForm = { edition, clinicName, specialty, mobile, consent };
  const errs = tried ? formErrors(form, captchaConfigured(), captchaToken) : {};

  function submit(e: FormEvent) {
    e.preventDefault();
    setTried(true);
    if (Object.keys(formErrors(form, captchaConfigured(), captchaToken)).length === 0) onSubmit({ ...form, captchaToken });
  }
  const bad = (k: keyof typeof errs) => (errs[k] ? { "aria-invalid": true as const } : {});
  return (
    <main className={styles.page}>
      <div className={`${styles.card} ${own.wide}`}>
        <h1 className={styles.title}>{t("title")}</h1>
        <p className={styles.subtitle}>{t("subtitle")}</p>
        {s.error && <div className={styles.formError} role="alert">{s.error}</div>}
        <form onSubmit={submit} noValidate>
          <fieldset className={own.group}>
            <legend className={styles.label}>{t("editionLabel")}</legend>
            <div className={own.editions}>
              {EDITIONS.map((k) => (
                <button key={k} type="button" className={own.edition} aria-pressed={edition === k} onClick={() => setEdition(k)}>{t(`edition.${k}`)}</button>
              ))}
            </div>
            {errs.edition && <div className={styles.fieldError} role="alert">{t("fieldRequired")}</div>}
          </fieldset>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="suName">{t("clinicName")}</label>
            <input id="suName" className={styles.input} maxLength={120} autoComplete="organization" value={clinicName} onChange={(e) => setClinicName(e.target.value)} {...bad("clinicName")} />
            {errs.clinicName && <div className={styles.fieldError} role="alert">{t("fieldRequired")}</div>}
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="suSpec">{t("specialtyLabel")}</label>
            <select id="suSpec" className={styles.input} value={specialty} onChange={(e) => setSpecialty(e.target.value as SignupSpecialty | "")} {...bad("specialty")}>
              <option value="">{t("specialtyPick")}</option>
              {SIGNUP_SPECIALTIES.map((k) => <option key={k} value={k}>{t(`specialty.${k}`)}</option>)}
            </select>
            {errs.specialty && <div className={styles.fieldError} role="alert">{t("fieldRequired")}</div>}
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="suMobile">{t("mobile")}</label>
            <input id="suMobile" className={styles.input} type="tel" inputMode="tel" autoComplete="tel" dir="ltr" value={mobile} onChange={(e) => setMobile(e.target.value)} {...bad("mobile")} />
            <div className={styles.hint}>{t("mobileHint")}</div>
            {errs.mobile && <div className={styles.fieldError} role="alert">{t("fieldRequired")}</div>}
          </div>
          <div className={own.consent}>
            <input id="suConsent" type="checkbox" checked={consent} onChange={(e) => setConsent(e.target.checked)} {...bad("consent")} />
            <label htmlFor="suConsent">{t("consent")}</label>
          </div>
          {errs.consent && <div className={styles.fieldError} role="alert">{t("fieldRequired")}</div>}
          <div className={styles.field}><Captcha label={t("captchaLabel")} onToken={setCaptchaToken} /></div>
          {errs.captcha && <div className={styles.fieldError} role="alert">{t("captchaRequired")}</div>}
          <button className={styles.submit} type="submit" disabled={s.busy}>{s.busy ? t("submitting") : t("submit")}</button>
        </form>
      </div>
    </main>
  );
}

export function OtpStepView({ s, onVerify, onBack }: { s: SignupState; onVerify: (otp: string) => void; onBack: () => void }) {
  const t = useTranslations("login.signup");
  const [otp, setOtp] = useState("");
  return (
    <main className={styles.page}>
      <div className={styles.card}>
        <h1 className={styles.title}>{t("otp.title")}</h1>
        <p className={styles.subtitle}>{t("otp.subtitle", { channel: s.channel ?? "SMS" })}</p>
        {s.error && <div className={styles.formError} role="alert">{s.error}</div>}
        <form onSubmit={(e) => { e.preventDefault(); if (otpValid(otp)) onVerify(otp); }} noValidate>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="suOtp">{t("otp.code")}</label>
            <input id="suOtp" className={`${styles.input} ${own.otp}`} inputMode="numeric" autoComplete="one-time-code" maxLength={6} dir="ltr"
              value={otp} onChange={(e) => setOtp(e.target.value.replace(/\D/g, ""))} />
          </div>
          <button className={styles.submit} type="submit" disabled={s.busy || !otpValid(otp)}>{s.busy ? t("otp.verifying") : t("otp.verify")}</button>
        </form>
        <button type="button" className={own.link} onClick={onBack}>{t("otp.other")}</button>
      </div>
    </main>
  );
}

export function LaunchView({ s, status, slow, onRetry }: { s: SignupState; status: SignupStatus | null; slow: boolean; onRetry: () => void }) {
  const t = useTranslations("login.signup");
  const stage = stageOf(status);
  if (s.view === "failed") {
    return (
      <main className={styles.page}>
        <div className={styles.card}>
          <h1 className={styles.title}>{t("launch.failedTitle")}</h1>
          <div className={styles.formError} role="alert">{s.error ?? t("errors.failed")}</div>
          <button type="button" className={styles.submit} onClick={onRetry}>{t("launch.retry")}</button>
        </div>
      </main>
    );
  }
  return (
    <main className={styles.page}>
      <div className={styles.card}>
        <h1 className={styles.title}>{t("launch.title")}</h1>
        <div className={own.status} role="status" aria-live="polite">
          <span>{stage === "ready" ? (status?.loginCode ? t("launch.ready") : t("launch.readyManual")) : stage === "provisioning" ? t("launch.provisioning") : t("launch.queued")}</span>
          {slow && stage !== "ready" && <span>{t("launch.slow")}</span>}
          {stage === "ready" && !status?.loginCode && <Link className={own.link} href="/login">{t("launch.signIn")}</Link>}
        </div>
      </div>
    </main>
  );
}
