// FEF-042: the patient app's languages. hi-Latn (Hinglish, Hindi in Latin script) is a patient-only code, so it lives here and not in
// the staff locale list of @nabd/i18n; ta, ml and bn are already there.
import { dirOf, matchAcceptLanguage } from "@nabd/i18n";

export const PATIENT_LOCALES = ["en", "hi", "hi-Latn", "kn", "te", "ta", "ml", "bn"] as const;
export type PatientLocale = (typeof PATIENT_LOCALES)[number];
export const DEFAULT_PATIENT_LOCALE: PatientLocale = "en";
/** Label of each language in its own script, for the language picker. */
export const PATIENT_LOCALE_LABELS: Record<PatientLocale, string> = {
  en: "English", hi: "हिन्दी", "hi-Latn": "Hinglish", kn: "ಕನ್ನಡ", te: "తెలుగు", ta: "தமிழ்", ml: "മലയാളം", bn: "বাংলা",
};
export const isPatientLocale = (v: unknown): v is PatientLocale => typeof v === "string" && (PATIENT_LOCALES as readonly string[]).includes(v);
export const patientDir = (l: PatientLocale): "ltr" | "rtl" => (l === "hi-Latn" ? "ltr" : dirOf(l));

/** Best patient language for an Accept-Language header; "hi-Latn" wins only when it is listed before plain Hindi or any other match. */
export function matchPatientLanguage(header: string | null | undefined): PatientLocale {
  const base = matchAcceptLanguage(header);
  const tags = (header ?? "").split(",").map((p) => p.trim().split(";")[0].toLowerCase());
  const latn = tags.indexOf("hi-latn");
  if (latn >= 0 && (!base || tags.findIndex((t) => t.split("-")[0] === base) >= latn)) return "hi-Latn";
  return isPatientLocale(base) ? base : DEFAULT_PATIENT_LOCALE;
}
