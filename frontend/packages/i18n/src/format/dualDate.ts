// ADM-029: a date beside its Umm al-Qura Hijri date. Hijri is the platform's islamic-umalqura calendar (table driven, deterministic);
// a month fixed by moon sighting can differ by one day from what a clinic prints locally.

/** Day-month-year order for English, as the schedule already prints it. */
const tag = (lang: string) => (lang === "en" ? "en-GB" : lang);

const valid = /^(\d{4})-(\d{2})-(\d{2})$/;

function utcDate(iso: string): Date | null {
  const m = valid.exec(iso);
  if (!m) return null;
  const d = new Date(Date.UTC(+m[1]!, +m[2]! - 1, +m[3]!));
  return d.getUTCMonth() === +m[2]! - 1 && d.getUTCDate() === +m[3]! ? d : null; // rejects 2026-02-30 roll-over
}

/** "7 Jumada I 1448 AH" for a "YYYY-MM-DD" date; "" when the date is invalid. `lang` is a BCP 47 language ("en", "ar"). */
export function formatHijri(iso: string | null | undefined, lang = "en"): string {
  const d = utcDate(iso ?? "");
  if (!d) return "";
  return new Intl.DateTimeFormat(`${tag(lang)}-u-ca-islamic-umalqura-nu-latn`, { day: "numeric", month: "long", year: "numeric", timeZone: "UTC" }).format(d);
}

/** "21 Jun 2026 (6 Muharram 1448 AH)" with showHijri, the plain Gregorian date without it; "" when the date is invalid. */
export function formatDualDate(iso: string | null | undefined, opts: { showHijri: boolean; lang?: string }): string {
  const d = utcDate(iso ?? "");
  if (!d) return "";
  const lang = opts.lang ?? "en";
  const greg = new Intl.DateTimeFormat(`${tag(lang)}-u-ca-gregory-nu-latn`, { day: "numeric", month: "short", year: "numeric", timeZone: "UTC" }).format(d);
  return opts.showHijri ? `${greg} (${formatHijri(iso, lang)})` : greg;
}
