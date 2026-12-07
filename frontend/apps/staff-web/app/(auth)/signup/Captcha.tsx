"use client";

// ADM-003: the sign-up captcha box. Provider-neutral: any widget that renders into a `data-sitekey` / `data-callback` div
// (the usual contract) works; the site key and script URL come from the build. Unconfigured = no box.
import { useEffect } from "react";
import { CAPTCHA_SCRIPT_URL, CAPTCHA_SITE_KEY, captchaConfigured } from "../../lib/signupSession";

declare global { interface Window { nabdSignupCaptcha?: (token: string) => void } }

export default function Captcha({ label, onToken }: { label: string; onToken: (token: string) => void }) {
  useEffect(() => {
    if (!captchaConfigured()) return;
    window.nabdSignupCaptcha = onToken;
    const script = document.createElement("script");
    script.src = CAPTCHA_SCRIPT_URL;
    script.async = true;
    document.head.appendChild(script);
    return () => { script.remove(); delete window.nabdSignupCaptcha; };
  }, [onToken]);
  if (!captchaConfigured()) return null;
  return <div data-sitekey={CAPTCHA_SITE_KEY} data-callback="nabdSignupCaptcha" aria-label={label} />;
}
