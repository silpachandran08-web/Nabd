// CLN-049: pure logic behind the patch-test grid and the body map (the screen and its API calls follow once the client is regenerated).
// No clinical vocabulary is shipped: grades are the ICDRG symbols of the story; morphology is a label the clinic types.

export const GRADES = ["-", "?+", "+", "++", "+++", "IR"] as const;
export type Grade = (typeof GRADES)[number];

/** A result at these grades offers 'Add to allergy register' (the doctor decides; the same set as the server). */
const OFFER_REGISTER: ReadonlySet<string> = new Set(["++", "+++"]);

export function isGrade(value: string): value is Grade {
  return (GRADES as readonly string[]).includes(value);
}

export function offersAllergyRegister(grade: string): boolean {
  return OFFER_REGISTER.has(grade);
}

export type BodyView = "front" | "back";
export type Mark = { n: number; view: BodyView; x: number; y: number; morphology: string; note?: string | null };

export const MAX_MARKS = 99;

/** The next free mark number (marks are numbered 1.. per visit; a deleted number is reused). */
export function nextMarkNumber(marks: readonly Mark[]): number | null {
  const used = new Set(marks.map((m) => m.n));
  for (let n = 1; n <= MAX_MARKS; n++) if (!used.has(n)) return n;
  return null;
}

/** A tap at (px, py) inside an outline of the given size becomes a mark with x, y in 0..1 (4 decimals, as stored). */
export function markFromTap(marks: readonly Mark[], view: BodyView, px: number, py: number, width: number, height: number, morphology: string): Mark | null {
  const n = nextMarkNumber(marks);
  const label = morphology.trim();
  if (n === null || label === "" || width <= 0 || height <= 0) return null;
  const clamp = (v: number) => Math.min(1, Math.max(0, Math.round(v * 10000) / 10000));
  return { n, view, x: clamp(px / width), y: clamp(py / height), morphology: label.slice(0, 60) };
}

/** What the outline draws for one side: this visit's marks, and the previous visit's marks as a faded overlay when asked. */
export function overlayFor(view: BodyView, current: readonly Mark[], previous: readonly Mark[] | null, showPrevious: boolean) {
  return {
    current: current.filter((m) => m.view === view),
    previous: showPrevious && previous ? previous.filter((m) => m.view === view) : [],
  };
}

export type ReadingDue = { hours: 48 | 72; dueAt: string };

/** A reading is due on the clinic date of its due instant or after, until it is recorded. */
export function readingsDue(due48: string, due72: string, recorded: readonly number[], today: string, clinicDate: (iso: string) => string): ReadingDue[] {
  const out: ReadingDue[] = [];
  for (const [hours, dueAt] of [[48, due48], [72, due72]] as const) {
    if (!recorded.includes(hours) && clinicDate(dueAt) <= today) out.push({ hours, dueAt });
  }
  return out;
}
