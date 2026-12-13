"use client";

// ADM-003 / PLG-UI: public self-serve sign-up. details -> OTP -> status polling -> the owner's one-time code opens the demo clinic.
// Endpoints (TrialController): POST /public/trials, POST /public/trials/{id}/verify, GET /public/trials/{id}/status; the one-time
// code exchange is POST /public/trials/{id}/login (PLG-OTP, IN-4 s1). Until that exists the ready screen links to sign-in.
import { useEffect, useReducer, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import { useTranslations } from "next-intl";
import { ApiError, errorText, publicApi, reasonText } from "../../lib/api";
import { decodeAccessToken, landingPathFor } from "../../lib/session";
import { storeTokens } from "../../lib/apiClient";
import { POLL_LIMIT, POLL_MS, initialSignup, normalizeMobile, signupReducer, stageOf, type SignupStatus } from "../../lib/signup";
import { rememberSignupSpecialty } from "../../lib/signupSession";
import type { TokenPair } from "../login/loginMachine";
import { DetailsView, LaunchView, OtpStepView, type DetailsSubmit } from "./SignupViews";

export default function SignupPage() {
  const router = useRouter();
  const t = useTranslations("login.signup");
  const [s, dispatch] = useReducer(signupReducer, initialSignup);
  const [status, setStatus] = useState<SignupStatus | null>(null);
  const [slow, setSlow] = useState(false);
  const claim = useRef<string | null>(null); // verify's one-time claimToken: the status poll sends it back as X-Signup-Claim to get the login code

  const fail = (e: unknown) => {
    if (e instanceof ApiError && e.status === 429) {
      const wait = Number(e.problem.retryAfterSeconds);
      dispatch({ type: "error", message: Number.isFinite(wait) && wait > 0 ? t("errors.rateLimited", { seconds: wait }) : e.detail || t("errors.rateLimited", { seconds: 60 }), retryAfter: wait });
    } else if (e instanceof ApiError && e.status === 503) {
      dispatch({ type: "error", message: reasonText(e, t("errors.network")) }); // sign-up switched off: the visitor gets the server's reason, not "tell your clinic admin"
    } else dispatch({ type: "error", message: errorText(e, t("errors.network")) });
  };

  async function start(f: DetailsSubmit) {
    dispatch({ type: "busy" });
    try {
      const r = await publicApi.post<{ signupId: string; otpChannel: string }>("/public/trials", {
        clinicName: f.clinicName.trim(), specialty: f.specialty, edition: f.edition, mobile: normalizeMobile(f.mobile),
        consentToContact: f.consent, ...(f.captchaToken ? { captchaToken: f.captchaToken } : {}),
      });
      rememberSignupSpecialty(f.specialty); // ADM-007: the setup wizard preselects this specialty's starter price list
      dispatch({ type: "otpSent", signupId: r.signupId, channel: r.otpChannel });
    } catch (e) { fail(e); }
  }

  async function verify(otp: string) {
    if (!s.signupId) return;
    dispatch({ type: "busy" });
    try {
      const v = await publicApi.post<{ claimToken?: string }>(`/public/trials/${s.signupId}/verify`, { otp });
      claim.current = v.claimToken ?? null;
      dispatch({ type: "verified" });
    } catch (e) {
      if (e instanceof ApiError && (e.status === 400 || e.status === 422)) dispatch({ type: "error", message: t("errors.otpWrong") });
      else fail(e);
    }
  }

  async function launch(id: string, code: string) {
    try {
      const pair = await publicApi.post<TokenPair>(`/public/trials/${id}/login`, { code });
      storeTokens(pair);
      const claims = decodeAccessToken(pair.accessToken);
      router.replace(landingPathFor(claims?.permissions ?? [], claims?.owner === true));
    } catch (e) { dispatch({ type: "failed", message: errorText(e, t("errors.failed")) }); }
  }

  // Poll the provisioning job; the first answer with a login code opens the clinic. A dropped call is not a failed job.
  useEffect(() => {
    if (s.view !== "launching" || !s.signupId) return;
    const id = s.signupId;
    let live = true, tries = 0;
    const timer = setInterval(async () => {
      tries += 1;
      if (tries === POLL_LIMIT / 3) setSlow(true);
      if (tries > POLL_LIMIT) { clearInterval(timer); dispatch({ type: "failed", message: t("errors.failed") }); return; }
      try {
        const st = await publicApi.get<SignupStatus>(`/public/trials/${id}/status`, claim.current ? { headers: { "X-Signup-Claim": claim.current } } : undefined);
        if (!live) return;
        setStatus(st);
        const stage = stageOf(st);
        if (stage === "failed") { clearInterval(timer); dispatch({ type: "failed", message: t("errors.failed") }); }
        else if (stage === "ready") {
          clearInterval(timer);
          if (st.loginCode) await launch(id, st.loginCode);
        }
      } catch { /* keep polling */ }
    }, POLL_MS);
    return () => { live = false; clearInterval(timer); };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- launch/t are stable for the life of one polling run
  }, [s.view, s.signupId]);

  const again = () => { setStatus(null); setSlow(false); dispatch({ type: "reset" }); };
  if (s.view === "otp") return <OtpStepView s={s} onVerify={verify} onBack={again} />;
  if (s.view === "launching" || s.view === "failed") return <LaunchView s={s} status={status} slow={slow} onRetry={again} />;
  return <DetailsView s={s} onSubmit={start} />;
}
