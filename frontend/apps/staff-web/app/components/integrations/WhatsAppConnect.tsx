"use client";
// COM-017 owner.integrations: connect the clinic's own WhatsApp number. The button is shown DISABLED with the upgrade path when the plan
// lacks `own_whatsapp_number` (the one exception to "restricted controls are absent"). Meta's popup returns a one-time code; it goes
// straight into the POST with a step-up (authenticator code, target "whatsapp-signup") and is never kept, logged or shown.
import Link from "next/link";
import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import Icon from "../ui/Icon";
import styles from "./whatsappConnect.module.css";
import { api } from "../../lib/api";
import { requestStepUpToken } from "../../lib/stepUp";
import {
  META_GRAPH_VERSION, META_SDK_URL, SIGNUP_TARGET, STEPS, canConnect, connectState, isSettling, ownSender, parseSignupMessage, signupErrorKey, stepIndex,
  type WhatsAppOverview,
} from "../../lib/whatsappSignup";

type Fb = { init: (o: Record<string, unknown>) => void; login: (cb: (r: { authResponse?: { code?: string } | null }) => void, o: Record<string, unknown>) => void };
declare global { interface Window { FB?: Fb; } }

const POLL_MS = 15_000;

function loadSdk(appId: string): Promise<Fb> {
  return new Promise((resolve, reject) => {
    const ready = () => { window.FB!.init({ appId, autoLogAppEvents: true, xfbml: false, version: META_GRAPH_VERSION }); resolve(window.FB!); };
    if (window.FB) return ready();
    const s = document.createElement("script");
    s.src = META_SDK_URL; s.async = true; s.crossOrigin = "anonymous";
    s.onload = ready; s.onerror = () => reject(new Error("sdk"));
    document.head.appendChild(s);
  });
}

export default function WhatsAppConnect() {
  const t = useTranslations("common.whatsappConnect");
  const [data, setData] = useState<WhatsAppOverview | null>(null);
  const [loadFailed, setLoadFailed] = useState(false);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const popup = useRef<{ phoneNumberId: string; wabaId: string } | null>(null);

  const load = useCallback(async () => {
    try { setData(await api.get<WhatsAppOverview>("/integrations/whatsapp")); setLoadFailed(false); } catch { setLoadFailed(true); }
  }, []);

  useEffect(() => {
    let live = true; // the first load sets state in the callbacks, not in the effect body
    api.get<WhatsAppOverview>("/integrations/whatsapp").then((r) => { if (live) { setData(r); setLoadFailed(false); } }, () => { if (live) setLoadFailed(true); });
    return () => { live = false; };
  }, []);

  const own = ownSender(data);
  const settling = isSettling(own);
  useEffect(() => {
    if (!settling) return;
    const id = setInterval(() => void load(), POLL_MS);
    return () => clearInterval(id);
  }, [settling, load]);

  useEffect(() => {
    const onMessage = (e: MessageEvent) => { const m = parseSignupMessage(e.origin, e.data); if (m && "phoneNumberId" in m) popup.current = m; };
    window.addEventListener("message", onMessage);
    return () => window.removeEventListener("message", onMessage);
  }, []);

  async function connect() {
    if (busy || !data?.metaAppId || !data.metaConfigId) return;
    setBusy(true); setErr(null); popup.current = null;
    try {
      const fb = await loadSdk(data.metaAppId);
      const metaCode = await new Promise<string | null>((resolve) => {
        fb.login((r) => resolve(r.authResponse?.code ?? null), {
          config_id: data.metaConfigId, response_type: "code", override_default_response_type: true,
          extras: { setup: {}, featureType: "", sessionInfoVersion: "3" },
        });
      });
      const picked = popup.current as { phoneNumberId: string; wabaId: string } | null;
      if (!metaCode || !picked) { setErr(t("errors.cancelled")); return; }
      const su = await requestStepUpToken(code, SIGNUP_TARGET);
      if ("error" in su) { setErr(su.error); return; }
      await api.post("/integrations/whatsapp/embedded-signup", { code: metaCode, phoneNumberId: picked.phoneNumberId, wabaId: picked.wabaId },
        { headers: { "X-Step-Up-Token": su.token } });
      setCode("");
      await load();
    } catch (x) {
      setErr(x instanceof Error && x.message === "sdk" ? t("errors.sdk") : t(`errors.${signupErrorKey(x)}`));
    } finally { setBusy(false); }
  }

  const state = connectState(data);
  const idx = own ? stepIndex(own.status) : -1;

  return (
    <section className={styles.card} aria-labelledby="wa-connect-h" data-testid="whatsapp-connect">
      <h2 id="wa-connect-h" className={styles.h2}><Icon name="shield" size={18} />{t("title")}</h2>
      {loadFailed && !data ? (
        <div className={styles.error} role="alert">
          {t("loadFailed")}{" "}
          <button type="button" className={styles.btn} onClick={() => void load()}>{t("retry")}</button>
        </div>
      ) : state === "loading" ? (
        <p className={styles.hint} role="status">{t("loading")}</p>
      ) : (
        <>
          <p className={styles.text}>{t("lead")}</p>
          {state === "upgrade" && (
            <>
              <button type="button" className={styles.btnPrimary} disabled aria-disabled="true" data-testid="whatsapp-connect-button">{t("connect")}</button>
              <p className={styles.hint} role="status" data-testid="whatsapp-upgrade">
                {data?.upgradePlan ? t("upgradeNamed", { plan: data.upgradePlan }) : t("upgrade")}{" "}
                <Link href="/plan">{t("seePlans")}</Link>
              </p>
            </>
          )}
          {state === "unavailable" && (
            <>
              <button type="button" className={styles.btnPrimary} disabled aria-disabled="true" data-testid="whatsapp-connect-button">{t("connect")}</button>
              <p className={styles.hint} role="status">{t("unavailable")}</p>
            </>
          )}
          {state === "ready" && (
            <div className={styles.row}>
              <label className={styles.label} htmlFor="wa-otp">{t("codeLabel")}</label>
              <input id="wa-otp" className={styles.input} inputMode="numeric" autoComplete="one-time-code" maxLength={6} dir="ltr" value={code}
                onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} />
              <button type="button" className={styles.btnPrimary} disabled={busy || !canConnect(code)} onClick={() => void connect()} data-testid="whatsapp-connect-button">
                {busy ? t("connecting") : t("connect")}
              </button>
            </div>
          )}
          {err && <div className={styles.error} role="alert">{err}</div>}
          {own && (
            <>
              <ol className={styles.steps} aria-label={t("progress")}>
                {STEPS.map((s, i) => (
                  <li key={s} className={`${styles.step} ${i <= idx ? styles.stepDone : ""}`} aria-current={i === idx ? "step" : undefined}>{t(`steps.${s}`)}</li>
                ))}
              </ol>
              <dl className={styles.meta}>
                <dt>{t("number")}</dt><dd dir="ltr">{own.displayPhone ?? "-"}</dd>
                <dt>{t("name")}</dt><dd>{own.displayName ?? "-"}</dd>
                {own.templatesTotal ? (<><dt>{t("templates")}</dt><dd>{t("templatesOf", { done: own.templatesSubmitted ?? 0, total: own.templatesTotal })}</dd></>) : null}
                {own.qualityRating ? (<><dt>{t("quality")}</dt><dd>{own.qualityRating}</dd></>) : null}
              </dl>
              {own.status === "restricted" && <p className={styles.error} role="status">{t("restricted")}</p>}
            </>
          )}
          {data?.entitled && data.sharedFallback && <p className={styles.hint} data-testid="whatsapp-shared-note">{t("sharedFallback")}</p>}
        </>
      )}
    </section>
  );
}
