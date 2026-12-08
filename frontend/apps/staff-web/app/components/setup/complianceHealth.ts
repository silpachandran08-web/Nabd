// ADM-033: the compliance health card's pure rules (order, tally, worst light, a safe link). No I/O.
export type LightStatus = "green" | "amber" | "red" | "unknown";
export type Light = { code: string; status: LightStatus; summary: string; fixUrl: string | null };
export type Card = { lights: Light[] };

/** The 3x3 grid's order; a code the server adds later is shown after these. */
export const CODES = ["licences", "tax_registration", "dpa", "data_residency", "retention", "consent_coverage", "patient_requests", "message_templates", "breach_drill"] as const;

const RANK: Record<LightStatus, number> = { red: 3, amber: 2, unknown: 1, green: 0 };
export const TONE = { green: "ok", amber: "warn", red: "danger", unknown: "neutral" } as const;

export function sortLights(lights: readonly Light[]): Light[] {
  const at = (c: string) => { const i = (CODES as readonly string[]).indexOf(c); return i < 0 ? CODES.length : i; };
  return [...lights].sort((a, b) => at(a.code) - at(b.code));
}

export function tally(lights: readonly Light[]): Record<LightStatus, number> {
  const t: Record<LightStatus, number> = { red: 0, amber: 0, green: 0, unknown: 0 };
  for (const l of lights) if (l.status in t) t[l.status] += 1;
  return t;
}

/** The overview tile shows the worst light: red, then amber, then unknown (not known good), then green. An empty card is unknown. */
export function worst(lights: readonly Light[]): LightStatus {
  return lights.reduce<LightStatus>((w, l) => (RANK[l.status] > RANK[w] ? l.status : w), lights.length === 0 ? "unknown" : "green");
}

/** A link from the server is followed only when it is a path inside this app (never another site). */
export function safeFix(url: string | null | undefined): string | null {
  return typeof url === "string" && /^\/[^/\\]/.test(url) ? url : null;
}
