// FEF-061: patient catalogue (packages/i18n/messages/<locale>/patient.json), picked on the server so only one language reaches the phone.
import { LOCALE_HEADER } from "@nabd/i18n";
import { DEFAULT_PATIENT_LOCALE, PATIENT_LOCALES, isPatientLocale, type PatientLocale } from "./patientLocales";
import { headers } from "next/headers";
import en from "@nabd/i18n/messages/en/patient.json";
import hi from "@nabd/i18n/messages/hi/patient.json";
import kn from "@nabd/i18n/messages/kn/patient.json";
import te from "@nabd/i18n/messages/te/patient.json";
import hiLatn from "@nabd/i18n/messages/hi-Latn/patient.json";
import ta from "@nabd/i18n/messages/ta/patient.json";
import ml from "@nabd/i18n/messages/ml/patient.json";
import bn from "@nabd/i18n/messages/bn/patient.json";

export type Messages = Record<keyof typeof en, string>;
const CATALOGUES: Record<PatientLocale, Messages> = { en, hi, "hi-Latn": hiLatn, kn, te, ta, ml, bn };
/** Languages this app ships a full catalogue for (the picker lists exactly these). */
export { PATIENT_LOCALES };

export async function currentLocale(): Promise<PatientLocale> {
  const v = (await headers()).get(LOCALE_HEADER);
  return isPatientLocale(v) ? v : DEFAULT_PATIENT_LOCALE;
}

export const messagesFor = (locale: PatientLocale): Messages => CATALOGUES[locale] ?? en;
