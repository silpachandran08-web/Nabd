// PHL-046: the bench's rules. Pure, so they are unit tested (tests/unit/w6-phl046-lab-bench.test.mjs).
// shortcut: the response types are written here, not imported from the generated client, so the screen does not wait for a client regeneration.

export type ReceiptResult = { received: string[]; unknown: string[]; notReceivable: string[]; missing: string[] };
export type SampleEvent = { fromStatus?: string | null; toStatus: string; actorName?: string | null; at: string; note?: string | null };
export type Timeline = { sampleId: string; accession: string; status: string; events: SampleEvent[] };
export type Manifest = { id: string; fromLocation: string; toLocation?: string | null; sentAt: string; accessions: string[] };

export const REJECT_REASONS = ["haemolysed", "clotted", "insufficient", "mislabelled", "other"] as const;
export type RejectReason = (typeof REJECT_REASONS)[number];

/** A typed or scanned value: trimmed, upper case, as the server stores accessions. Empty when there is nothing to send. */
export const normaliseAccession = (raw: string): string => raw.trim().toUpperCase();

/** Several accessions pasted or scanned in one go: split on spaces, commas and new lines, de-duplicated, order kept. */
export function parseAccessions(raw: string): string[] {
  return [...new Set(raw.split(/[\s,;]+/).map(normaliseAccession).filter(Boolean))];
}

/** The note is required for "other" and only then; a blank note is not sent. */
export function rejectBody(reason: RejectReason, note: string): { reason: RejectReason; note?: string } | null {
  const n = note.trim();
  if (reason === "other" && !n) return null;
  return n ? { reason, note: n } : { reason };
}

/** A sample can still be rejected only before it is processed. */
export const canReject = (status: string): boolean => ["collected", "in_transit", "received"].includes(status);
