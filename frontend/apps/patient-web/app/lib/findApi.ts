// ACC-050: the calls the find-a-doctor pages make to patient-access-edge (the public search of ACC-049 and the booking API of ACC-047).
//
//   GET  {edge}/public/v1/search?specialty&lang&date&limit&cursor   -> SearchResult  (q is POSTed nowhere: free text stays in memory, see FindSearch)
//   GET  {edge}/public/v1/sites/{slug}                              -> Site
//   GET  {edge}/public/v1/sites/{slug}/availability?doctorId&date   -> {date, slots[]}
//   POST {edge}/public/v1/auth/otp/request {siteSlug, phone}       -> 202 {challengeId}
//   POST {edge}/public/v1/auth/otp/verify {siteSlug, challengeId, code} -> {session}
//   GET  {edge}/public/v1/sites/{slug}/members                      -> {members[]}   (Bearer session)
//   POST {edge}/public/v1/bookings (Idempotency-Key, Bearer)        -> 201 {status, slaDueAt, deposit?}
//
// The session lives in component state only. Nothing here puts a phone number, code or symptom text in a URL.

export const EDGE_BASE = (process.env.NEXT_PUBLIC_PATIENT_EDGE_BASE_URL ?? "http://localhost:8081").replace(/\/$/, "");
const TIMEOUT_MS = 15000;

export const SLUG = /^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$/;
export const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export type SearchItem = {
  doctorId: string; doctorName: string; clinicName: string; clinicSlug: string | null; specialty: string | null;
  languages: string[]; nextSlot: string | null; waitBand: string | null; distanceKm: number | null;
};
export type SearchResult = { items: SearchItem[]; nextCursor: string | null; emergency?: { numbers: string[] } };
export type SiteView = { clinicName: string; logoUrl: string | null; introText: string | null; languages: string[]; timeZone: string; doctors: { doctorId: string; name: string }[] };
export type Member = { patientRef: string; firstName: string; relation: string };
export type BookResult = { status: string; slaDueAt?: string | null; deposit?: { url: string; amountMinor: number; currency: string } };

/** Why a call failed, in the terms the UI shows. Unknown code and wrong code are one answer (no enumeration). */
export type FindFailure = "network" | "rate_limited" | "wrong_code" | "slot_taken" | "not_registered" | "not_found" | "bad_request";
export class FindApiError extends Error {
  failure: FindFailure;
  constructor(failure: FindFailure) { super(failure); this.failure = failure; }
}

export function failureOfStatus(status: number, code: string | null): FindFailure {
  if (status === 429) return "rate_limited";
  if (status === 401) return "wrong_code";
  if (status === 404) return "not_found";
  if (status === 409) return code === "SLOT_TAKEN" ? "slot_taken" : code === "NOT_REGISTERED" ? "not_registered" : "bad_request";
  if (status >= 400 && status < 500) return "bad_request";
  return "network";
}

type Fetch = typeof fetch;

async function call<R>(f: Fetch, path: string, init: RequestInit & { session?: string; key?: string } = {}): Promise<R> {
  const { session, key, ...rest } = init;
  const headers = new Headers(rest.headers);
  if (session) headers.set("Authorization", `Bearer ${session}`);
  if (key) headers.set("Idempotency-Key", key);
  if (rest.body) headers.set("Content-Type", "application/json");
  let res: Response;
  try {
    res = await f(`${EDGE_BASE}${path}`, { ...rest, headers, credentials: "omit", referrerPolicy: "no-referrer", signal: AbortSignal.timeout(TIMEOUT_MS) });
  } catch { throw new FindApiError("network"); }
  if (!res.ok) {
    let code: string | null = null;
    try { const b = (await res.clone().json()) as { code?: unknown }; code = typeof b.code === "string" ? b.code : null; } catch { /* no body */ }
    throw new FindApiError(failureOfStatus(res.status, code));
  }
  return res.json() as Promise<R>;
}

const enc = encodeURIComponent;

export function searchUrl(p: { q?: string; specialty?: string; lang?: string; cursor?: string | null; limit?: number }): string {
  const u = new URLSearchParams();
  if (p.q) u.set("q", p.q);
  if (p.specialty) u.set("specialty", p.specialty);
  if (p.lang) u.set("lang", p.lang);
  if (p.cursor) u.set("cursor", p.cursor);
  u.set("limit", String(p.limit ?? 20));
  return `/public/v1/search?${u}`;
}

export const findApi = (f: Fetch = (...a) => fetch(...a)) => ({
  // q goes to the search call only because the endpoint is a GET; it is never put in the page URL, history or storage by this app.
  search: (p: Parameters<typeof searchUrl>[0]) => call<SearchResult>(f, searchUrl(p), { cache: "no-store" }),
  site: (slug: string) => call<SiteView>(f, `/public/v1/sites/${enc(slug)}`),
  slots: (slug: string, doctorId: string, date: string) => call<{ date: string; slots: string[] }>(f, `/public/v1/sites/${enc(slug)}/availability?doctorId=${enc(doctorId)}&date=${enc(date)}`),
  requestOtp: (siteSlug: string, phone: string) => call<{ challengeId: string }>(f, "/public/v1/auth/otp/request", { method: "POST", body: JSON.stringify({ siteSlug, phone }) }),
  verifyOtp: (siteSlug: string, challengeId: string, code: string) => call<{ session: string }>(f, "/public/v1/auth/otp/verify", { method: "POST", body: JSON.stringify({ siteSlug, challengeId, code }) }),
  members: (slug: string, session: string) => call<{ members: Member[] }>(f, `/public/v1/sites/${enc(slug)}/members`, { session, cache: "no-store" }),
  book: (b: { siteSlug: string; doctorId: string; slotStart: string; forPatientRef?: string }, session: string, key: string) =>
    call<BookResult>(f, "/public/v1/bookings", { method: "POST", body: JSON.stringify({ ...b, via: "web" }), session, key }),
});
