// CLN-045: quick-consult mode, pure rules (no React) so they can be tested without a browser. Quick mode is only a layout over the
// same note, diagnosis and prescription state as the full consult: nothing here reads or writes a separate model.
import type { CloseIssue } from "../closeout/closeLogic";

/** Profile switch: GP-01 quick mode is on only when the doctor's primary specialty profile config says `quickConsult: true`
 * (GET /v1/specialty/me, shipped by the profile registry migration). No profile, no config or any other value: off. */
export const quickEnabled = (me: { primary?: string | null; config?: { quickConsult?: unknown } | null } | null | undefined): boolean =>
  !!me?.primary && me.config?.quickConsult === true;

export type Mode = "auto" | "quick" | "full";
/** "auto" follows the profile; the doctor's own choice ("Full note" / "Quick mode") wins while the profile still allows quick mode. */
export const isQuick = (mode: Mode, allowed: boolean): boolean => allowed && mode !== "full";

/** The doctor's last choice survives a reload (a per-browser convenience only: storage can be blocked, then it is "auto"). */
export const MODE_KEY = "nabd.consult.mode";
type Store = Pick<Storage, "getItem" | "setItem">;
export function readMode(store: Store | undefined): Mode {
  try { const v = store?.getItem(MODE_KEY); return v === "quick" || v === "full" ? v : "auto"; } catch { return "auto"; }
}
export function saveMode(store: Store | undefined, mode: Mode): void {
  try { store?.setItem(MODE_KEY, mode); } catch { /* blocked storage: the choice just lasts until reload */ }
}

export const MAX_PHRASE_CHIPS = 12;
type Tpl = { id: string; name: string; subjective: string; favourite: boolean };
export type PhraseChip = { id: string; label: string; text: string };

/** Complaint chips: the doctor's own note templates that carry subjective text (favourites first, as the server sorts them). */
export function phraseChips(templates: Tpl[] | null | undefined): PhraseChip[] {
  return (templates ?? []).filter((t) => (t.subjective ?? "").trim() !== "")
    .slice(0, MAX_PHRASE_CHIPS).map((t) => ({ id: t.id, label: t.name, text: t.subjective.trim() }));
}

/** Where the chip text sits in Subjective as a whole block (start or after a blank line, end or before a blank line), or -1.
 * A substring inside the doctor's own sentence ("Fever" in "Fever for 3 days") is not the chip. */
function blockAt(subjective: string, t: string): number {
  for (let i = subjective.indexOf(t); i !== -1; i = subjective.indexOf(t, i + 1)) {
    const startsBlock = i === 0 || /\n[ \t]*\n[ \t]*$/.test(subjective.slice(0, i));
    const rest = subjective.slice(i + t.length);
    if (startsBlock && (/^\s*$/.test(rest) || /^[ \t]*\n[ \t]*\n/.test(rest))) return i;
  }
  return -1;
}

/** A chip is "on" when its text is already a whole block of the Subjective field, so a second tap takes it out again (never a duplicate). */
export const hasPhrase = (subjective: string, text: string): boolean => text.trim() !== "" && blockAt(subjective, text.trim()) !== -1;

/** Tap = append after a blank line (what the doctor typed is kept); tap again = remove exactly that block. */
export function togglePhrase(subjective: string, text: string): string {
  const t = text.trim();
  if (t === "") return subjective;
  const i = blockAt(subjective, t);
  if (i === -1) return subjective.trim() === "" ? t : `${subjective.replace(/\s+$/, "")}\n\n${t}`;
  return (subjective.slice(0, i) + subjective.slice(i + t.length)).replace(/\n{3,}/g, "\n\n").trim();
}

/** What keeps Done disabled in quick mode: a diagnosis is needed and a started prescription must be signed first (the full
 * flow lets the doctor acknowledge these; the one-tap Done does not skip them). Same issue ids as the full close-out. */
export const doneBlockers = (issues: CloseIssue[]): CloseIssue[] => issues.filter((i) => i === "noDiagnosis" || i === "rxUnsigned");

/** Taps from opening the visit to Done for the story's routine follow-up (AC1): 2 complaint chips, 1 diagnosis chip, 1 favourite
 * set chip, Review and sign, Sign prescription, Done. No typing. Used by the test that guards the budget. */
export const ROUTINE_FOLLOW_UP_TAPS = ["complaint", "complaint", "diagnosis", "rxSet", "reviewAndSign", "signPrescription", "done"] as const;
