// ACC-047: pure rules of the owner "Booking page" form. They mirror the server's checks so the owner sees the problem before saving; the server stays the authority.
export const LANGUAGES = ["en", "hi", "ar", "kn", "te"] as const;
export const COLOURS = ["primary", "accent", "background", "text"] as const;
export type ColourKey = (typeof COLOURS)[number];

export type PageForm = {
  slug: string; customDomain: string; logoUrl: string; theme: Partial<Record<ColourKey, string>>; introText: string;
  doctorsShown: string[]; languages: string[]; origins: string; published: boolean;
};

const SLUG = /^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$/;
const DOMAIN = /^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$/i;
const ORIGIN = /^https:\/\/[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:\d{1,5})?$/i;

export const parseOrigins = (text: string): string[] => text.split(/[\s,]+/).map((s) => s.trim()).filter(Boolean);

/** An i18n key under queue.bookingPage.problem, or null when the form can be saved. */
export function formProblem(f: PageForm, shownCount = f.doctorsShown.length): string | null {
  if (!SLUG.test(f.slug)) return "slug";
  if (f.customDomain && !DOMAIN.test(f.customDomain.trim())) return "domain";
  if (f.logoUrl && (!f.logoUrl.startsWith("https://") || f.logoUrl.length > 500)) return "logo";
  for (const c of COLOURS) if (f.theme[c] && !/^#[0-9a-fA-F]{6}$/.test(f.theme[c] as string)) return "colour";
  if (f.introText.length > 500) return "intro";
  const origins = parseOrigins(f.origins);
  if (origins.length > 20 || origins.some((o) => !ORIGIN.test(o))) return "origins";
  if (f.languages.length === 0) return "languages";
  if (f.published && shownCount === 0) return "noDoctors";
  return null;
}

export function toRequest(f: PageForm) {
  const theme = Object.fromEntries(Object.entries(f.theme).filter(([, v]) => v));
  return {
    slug: f.slug.trim(), customDomain: f.customDomain.trim() || null, logoUrl: f.logoUrl.trim() || null, theme, introText: f.introText.trim() || null,
    doctorsShown: f.doctorsShown, languages: f.languages, allowedEmbedOrigins: parseOrigins(f.origins), published: f.published,
  };
}

type Site = { slug: string | null; customDomain: string | null; logoUrl: string | null; theme: Record<string, string>; introText: string | null; doctorsShown: string[]; languages: string[]; allowedEmbedOrigins: string[]; published: boolean };
export const fromSite = (s: Site): PageForm => ({
  slug: s.slug ?? "", customDomain: s.customDomain ?? "", logoUrl: s.logoUrl ?? "", theme: s.theme ?? {}, introText: s.introText ?? "",
  doctorsShown: s.doctorsShown, languages: s.languages, origins: s.allowedEmbedOrigins.join("\n"), published: s.published,
});

export const publicUrl = (origin: string, slug: string) => `${origin}/b/${slug}`;
export const embedSnippet = (origin: string, slug: string) => `<script src="${origin}/public/v1/widget.js" data-site="${slug}" async></script>`;
