// ADM-003 / PLG-UI: pure rules for the public /signup route and the demo watermark. React-free so they are unit-tested
// (tests/unit/in4-s2-signup.test.mjs). The page sends the requests (publicApi), the views only render this state.
import type { Entitlements } from "./entitlementRules";

export const EDITIONS = ["clinic", "polyclinic", "pharmacy", "lab"] as const;
export type Edition = (typeof EDITIONS)[number];
/** The values POST /v1/public/trials accepts (TrialService.SPECIALTIES). */
export const SIGNUP_SPECIALTIES = ["dermatology", "dental", "general_practice", "paediatrics"] as const;
export type SignupSpecialty = (typeof SIGNUP_SPECIALTIES)[number];

export type SignupStatus = { status: string; step?: string | null; loginCode?: string | null };
export type SignupView = "details" | "otp" | "launching" | "failed";
export type SignupState = {
  view: SignupView; signupId: string | null; channel: string | null; busy: boolean; error: string | null; retryAfter: number | null;
};
export const initialSignup: SignupState = { view: "details", signupId: null, channel: null, busy: false, error: null, retryAfter: null };

export type SignupAction =
  | { type: "busy" }
  | { type: "error"; message: string; retryAfter?: number | null }
  | { type: "otpSent"; signupId: string; channel: string }
  | { type: "verified" }
  | { type: "failed"; message: string }
  | { type: "reset" };

export function signupReducer(s: SignupState, a: SignupAction): SignupState {
  switch (a.type) {
    case "busy": return { ...s, busy: true, error: null, retryAfter: null };
    case "error": return { ...s, busy: false, error: a.message, retryAfter: a.retryAfter ?? null };
    case "otpSent": return { ...s, view: "otp", signupId: a.signupId, channel: a.channel, busy: false, error: null, retryAfter: null };
    case "verified": return { ...s, view: "launching", busy: false, error: null };
    case "failed": return { ...s, view: "failed", busy: false, error: a.message };
    case "reset": return initialSignup;
  }
}

/** Ten digits starting 6-9 are an Indian mobile typed without the country code; anything else must already be international. */
export function normalizeMobile(raw: string): string {
  const compact = raw.replace(/[\s()-]/g, "");
  return /^[6-9]\d{9}$/.test(compact) ? `+91${compact}` : compact;
}
export const mobileValid = (raw: string): boolean => /^\+\d{8,15}$/.test(normalizeMobile(raw));
export const otpValid = (v: string): boolean => /^\d{6}$/.test(v);

export type SignupForm = { edition: Edition | ""; clinicName: string; specialty: SignupSpecialty | ""; mobile: string; consent: boolean };
export type SignupErrors = Partial<Record<"edition" | "clinicName" | "specialty" | "mobile" | "consent" | "captcha", true>>;

/** Which fields still block the submit (the server needs a specialty from its list for every edition). */
export function formErrors(f: SignupForm, captchaNeeded: boolean, captchaToken: string): SignupErrors {
  const e: SignupErrors = {};
  if (!f.edition) e.edition = true;
  if (!f.clinicName.trim() || f.clinicName.trim().length > 120) e.clinicName = true;
  if (!f.specialty) e.specialty = true;
  if (!mobileValid(f.mobile)) e.mobile = true;
  if (!f.consent) e.consent = true;
  if (captchaNeeded && !captchaToken) e.captcha = true;
  return e;
}

export type Stage = "queued" | "provisioning" | "ready" | "failed";
export function stageOf(s: SignupStatus | null): Stage {
  const v = s?.status ?? "";
  if (v === "ready") return "ready";
  if (v === "failed" || v === "expired") return "failed";
  return v === "provisioning" ? "provisioning" : "queued";
}

export const POLL_MS = 2000;
/** About three minutes of polling, then the page says so instead of spinning for ever. */
export const POLL_LIMIT = 90;

/** ADM-007: the starter price-list specialty (setup/price-templates key) for the specialty picked at sign-up. */
const STARTER: Record<string, string> = { dermatology: "derma", dental: "dental", general_practice: "gp", paediatrics: "paediatric" };
export const starterSpecialtyFor = (signupSpecialty: string | null | undefined): string | null => (signupSpecialty ? STARTER[signupSpecialty] ?? null : null);

export const SIGNUP_SPECIALTY_KEY = "nabd_signup_specialty";

/** PLG-UI: the persistent demo bar shows for a clinic that is trialing; a converted clinic is `active`, so unconverted is implied. */
export const showDemoWatermark = (ent: Entitlements | null): boolean => ent?.tenantStatus === "trialing";
