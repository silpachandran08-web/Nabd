// ACC-002: queue moves are compare-and-set. Send the status the screen saw; a 409 STALE_STATUS names the real one.
export const moveBody = (status: string, expectedStatus: string): string => JSON.stringify({ status, expectedStatus });

const stage = (s: string): string => s.replace(/_/g, " ");

/** "Already moved to <stage>" for a stale-status problem, else null. "by <name>" when the 409 names who moved it (movedBy). */
export function staleMessage(p: { type?: string; currentStatus?: string; movedBy?: string } | null | undefined): string | null {
  if (!p || !p.type?.endsWith("stale-status") || !p.currentStatus) return null;
  return `Already moved to ${stage(p.currentStatus)}${p.movedBy ? ` by ${p.movedBy}` : ""}. Showing the latest.`;
}

/** Error text for a failed move response (stale -> friendly line; otherwise the Problem detail). */
export async function moveErrorMessage(res: Response, fallback: string): Promise<string> {
  const p = await res.json().catch(() => null);
  return staleMessage(p) ?? p?.detail ?? p?.title ?? fallback;
}
