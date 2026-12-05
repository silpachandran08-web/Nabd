// COM-056: the clinic's Google review settings (GET/PUT /v1/setup/review-settings). Pure: unit-tested directly.
export type ReviewSettings = {
  googleReviewUrl: string | null;
  delayMinutes: number;
  capMonths: number;
  gating: { enabled: boolean; riskAcknowledgedAt?: string | null };
};

// Same host list as the server (ReviewService.HOSTS); the server stays the judge (422 INVALID_REVIEW_LINK).
const HOSTS: Record<string, string> = { "g.page": "/", "search.google.com": "/local/writereview", "www.google.com": "/maps/", "maps.app.goo.gl": "/" };

export function validLink(v: string): boolean {
  const s = v.trim();
  if (s === "") return true; // empty clears the link
  try {
    const u = new URL(s);
    const prefix = HOSTS[u.hostname.toLowerCase()];
    return u.protocol === "https:" && !u.username && prefix !== undefined && s.length <= 500
      && u.pathname.length > prefix.length - (prefix.endsWith("/") ? 0 : 1) && u.pathname.startsWith(prefix) && !u.pathname.includes("..") && !u.search.includes("://");
  } catch {
    return false;
  }
}

/** The i18n key (under reviewSettings.invalid) of the first problem, or null. `riskConfirmed` is the owner's tick on the risk text. */
export function invalidReason(s: { url: string; delay: number; cap: number; gating: boolean; riskConfirmed: boolean }): string | null {
  if (!validLink(s.url)) return "link";
  if (!Number.isInteger(s.delay) || s.delay < 0 || s.delay > 10080) return "delay";
  if (!Number.isInteger(s.cap) || s.cap < 1 || s.cap > 24) return "cap";
  if (s.gating && !s.riskConfirmed) return "risk";
  return null;
}

/** The PUT body. Gating is sent on only with the acknowledgement time; the server records its own time. */
export function toBody(s: { url: string; delay: number; cap: number; gating: boolean; riskConfirmed: boolean }, now: Date): ReviewSettings {
  return {
    googleReviewUrl: s.url.trim() === "" ? null : s.url.trim(),
    delayMinutes: s.delay,
    capMonths: s.cap,
    gating: s.gating ? { enabled: true, riskAcknowledgedAt: now.toISOString() } : { enabled: false },
  };
}
