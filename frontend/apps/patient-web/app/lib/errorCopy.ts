// P-08: copy for the error boundaries. Each language is its own chunk, fetched only when a page has actually failed.
import { DEFAULT_PATIENT_LOCALE, isPatientLocale, matchPatientLanguage, type PatientLocale } from "./patientLocales.ts";

export type ErrorCopy = { errorTitle: string; errorHint: string; retry: string };
type Catalogue = { default: ErrorCopy };

export const ERROR_COPY_LOADERS: Record<PatientLocale, () => Promise<Catalogue>> = {
  en: () => import("@nabd/i18n/messages/en/patient.json"),
  hi: () => import("@nabd/i18n/messages/hi/patient.json"),
  "hi-Latn": () => import("@nabd/i18n/messages/hi-Latn/patient.json"),
  kn: () => import("@nabd/i18n/messages/kn/patient.json"),
  te: () => import("@nabd/i18n/messages/te/patient.json"),
  ta: () => import("@nabd/i18n/messages/ta/patient.json"),
  ml: () => import("@nabd/i18n/messages/ml/patient.json"),
  bn: () => import("@nabd/i18n/messages/bn/patient.json"),
};

/** Locale for a boundary: the page's lang attribute (set by the root layout), else the browser languages (root layout failed). */
export function errorLocale(lang: string | null | undefined, browserLanguages: readonly string[] = []): PatientLocale {
  if (isPatientLocale(lang)) return lang;
  return browserLanguages.length ? matchPatientLanguage(browserLanguages.join(",")) : DEFAULT_PATIENT_LOCALE;
}

export async function loadErrorCopy(locale: PatientLocale): Promise<ErrorCopy> {
  const { errorTitle, errorHint, retry } = (await ERROR_COPY_LOADERS[locale]()).default;
  return { errorTitle, errorHint, retry };
}
