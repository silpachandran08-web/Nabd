// CLN-011: smart phrases ('.fev' + space expands) and clinical settings, matching /v1/clinical/smart-phrases and
// /v1/clinical/settings. React-free so it is unit-tested (tests/unit/cln011-smart-phrases.test.mjs).

export type PhraseScope = "personal" | "clinic";
export type SmartPhrase = { code: string; text: string; scope: PhraseScope };
export type NoteSection = "subjective" | "objective" | "assessment" | "plan";
export type ClinicalSettings = {
  consultMinutes: number; noteSections: NoteSection[]; rxPrint: { genericFirst: boolean; language: string };
  defaultFollowUpDays: number; source: Record<string, "doctor" | "clinic" | "nabd">;
};

/** DOC-027 note template as /v1/clinical/note-templates returns it; shared by the consult and templates features. */
export type NoteTemplate = {
  id: string; name: string; subjective: string; objective: string; assessment: string; plan: string;
  tags: string[]; favourite: boolean; createdAt: string; updatedAt: string;
  /** CLN-011: clinic templates are shared with every doctor; only clinical:approve changes them. */
  scope?: PhraseScope; specialtyCode?: string | null; sections?: Record<string, string>;
};

export const PHRASE_CODE = /^\.[a-z0-9]{2,12}$/;
export const SOAP: NoteSection[] = ["subjective", "objective", "assessment", "plan"];

/** code -> text, a personal phrase winning over the clinic phrase with the same code. */
export function phraseMap(list: SmartPhrase[]): Map<string, string> {
  const m = new Map<string, string>();
  for (const p of list) if (p.scope === "clinic" && !m.has(p.code)) m.set(p.code, p.text);
  for (const p of list) if (p.scope === "personal") m.set(p.code, p.text);
  return m;
}

/**
 * Called when space is typed at `caret`: if the word just before the caret is a known code, returns the text with that code
 * replaced by its phrase plus the space, and the new caret. null = no phrase here, let the space through.
 */
export function expandPhrase(text: string, caret: number, phrases: Map<string, string>): { text: string; caret: number } | null {
  const before = text.slice(0, caret);
  const m = /(^|\s)(\.[a-z0-9]{2,12})$/.exec(before);
  if (!m) return null;
  const phrase = phrases.get(m[2]);
  if (phrase === undefined) return null;
  const start = caret - m[2].length;
  const head = text.slice(0, start) + phrase + " ";
  return { text: head + text.slice(caret), caret: head.length };
}

/** Sections shown on the consult: the configured ones, plus any hidden one that already holds text (never hide what was written). */
export function visibleSections(configured: NoteSection[] | undefined, note: Partial<Record<NoteSection, string>>): Set<NoteSection> {
  const on = new Set<NoteSection>(configured && configured.length > 0 ? configured : SOAP);
  for (const k of SOAP) if ((note[k] ?? "").trim() !== "") on.add(k);
  return on;
}
