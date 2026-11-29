// PHL-015: pure rules of the "balances waiting" banner after a goods receipt (no React, so node:test covers them).

/** GET /pharmacy/open-balances (only what the banner reads; the generated client has no type for it until it is regenerated). */
export type OpenBalancePage = { items: { entry: { id: string } }[]; nextCursor?: string | null };
export type NotifyResult = { accepted: number; skipped: number };

/** The server accepts at most 50 entries per notify call. */
export const NOTIFY_CHUNK = 50;

/** Distinct entry ids across the pages of every received item, in first-seen order (one patient may wait for two of the items). */
export function entryIds(pages: readonly OpenBalancePage[]): string[] {
  return [...new Set(pages.flatMap((p) => p.items.map((i) => i.entry.id)))];
}

export function chunks<T>(ids: readonly T[], size = NOTIFY_CHUNK): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < ids.length; i += size) out.push(ids.slice(i, i + size));
  return out;
}

export const addResults = (rs: readonly NotifyResult[]): NotifyResult => rs.reduce((a, r) => ({ accepted: a.accepted + r.accepted, skipped: a.skipped + r.skipped }), { accepted: 0, skipped: 0 });
