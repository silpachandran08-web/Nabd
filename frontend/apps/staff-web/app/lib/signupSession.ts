// PLG-UI: the browser side of /signup that is not React: remembering the sign-up specialty (ADM-007) and the optional captcha widget.
import { SIGNUP_SPECIALTY_KEY, starterSpecialtyFor } from "./signup";

export function rememberSignupSpecialty(specialty: string): void {
  try { sessionStorage.setItem(SIGNUP_SPECIALTY_KEY, specialty); } catch { /* private mode: the owner just picks the list */ }
}

/** The starter list to preselect in the setup wizard, once: reading it clears it so a later visit starts blank. */
export function takeStarterSpecialty(): string | null {
  try {
    const v = sessionStorage.getItem(SIGNUP_SPECIALTY_KEY);
    if (v) sessionStorage.removeItem(SIGNUP_SPECIALTY_KEY);
    return starterSpecialtyFor(v);
  } catch { return null; }
}

/** The widget's site key and script come from the build; absent means no captcha box (the server still fails closed when it requires one). */
export const CAPTCHA_SITE_KEY = process.env.NEXT_PUBLIC_SIGNUP_CAPTCHA_SITE_KEY ?? "";
export const CAPTCHA_SCRIPT_URL = process.env.NEXT_PUBLIC_SIGNUP_CAPTCHA_SCRIPT_URL ?? "";
export const captchaConfigured = (): boolean => !!CAPTCHA_SITE_KEY && !!CAPTCHA_SCRIPT_URL;
