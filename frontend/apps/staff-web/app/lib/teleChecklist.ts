// CLN-059: the doctor's pre-call checklist as plain data, so the gate is one tested function. The server checks the same rules
// (PUT /clinical/teleconsults/{id}/checks, POST .../room answers 409 CHECKS_INCOMPLETE); this only decides what the screen enables.

export type IdentityMethod = "known_patient" | "photo_id" | "verbal_demographics";
export type Consent = "implied_patient_initiated" | "explicit";
export type Modality = "video" | "audio" | "text";

export type Checklist = {
  identityMethod: IdentityMethod | "";
  idType: string;
  consent: Consent | "";
  recordingConsent: boolean;
  modality: Modality | "";
  devicesChecked: boolean; // the doctor's own camera, microphone and network check: a prompt, not stored
};

export type Session = {
  exists: boolean; firstConsult: boolean; checksComplete: boolean; modality: Modality | null;
  startedAt: string | null; endedAt: string | null; durationSeconds: number | null; deviceCheckAt: string | null;
};

export const EMPTY: Checklist = { identityMethod: "", idType: "", consent: "", recordingConsent: false, modality: "", devicesChecked: false };

/** Why Start is still off, as the catalogue key of the missing step (null = Start may be pressed). A first consult needs the ID type. */
export function missingStep(c: Checklist, firstConsult: boolean): "identity" | "idType" | "consent" | "modality" | "devices" | null {
  if (!c.identityMethod) return "identity";
  if ((firstConsult || c.identityMethod === "photo_id") && c.idType.trim() === "") return "idType";
  if (!c.consent) return "consent";
  if (!c.modality) return "modality";
  if (!c.devicesChecked) return "devices";
  return null;
}

/** The body of PUT /clinical/teleconsults/{queueEntryId}/checks. */
export function checksBody(c: Checklist) {
  const idType = c.idType.trim();
  return {
    identityVerified: idType ? { method: c.identityMethod, idType } : { method: c.identityMethod },
    consent: c.consent, recordingConsent: c.recordingConsent, modality: c.modality,
  };
}

export const ended = (s: Session | null): boolean => !!s?.endedAt;
export const running = (s: Session | null): boolean => !!s?.startedAt && !s.endedAt;

/** "14 min" style length for the visit record (whole minutes, at least 1 once the call ran). */
export function minutes(seconds: number | null): number | null {
  return seconds == null ? null : Math.max(seconds > 0 ? 1 : 0, Math.round(seconds / 60));
}
