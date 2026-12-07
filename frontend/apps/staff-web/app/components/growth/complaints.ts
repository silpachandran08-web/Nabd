// COM-058: the complaints queue's pure rules and shapes (levels, deadlines, which step is open to whom, the desk form's checks). No I/O.
export const CATEGORIES = ["waiting_time", "billing", "staff_behaviour", "cleanliness", "doctor_communication", "privacy", "service", "other"] as const;
export const DESK_CHANNELS = ["desk", "phone", "email"] as const;
export const STATUSES = ["open", "new", "in_progress", "escalated", "resolved", "closed"] as const;
export const MAX_TEXT = 2000;

export type Complaint = {
  id: string; complaintRef: string; category: string; channel: string; level: number; status: string; privacy: boolean;
  patientId: string | null; patientName: string | null; assignedStaffId: string | null; assignedStaffName: string | null;
  slaDueAt: string; statutoryDueAt: string | null; acknowledgedAt: string | null; resolvedAt: string | null; createdAt: string; pastSla: boolean;
};
export type ComplaintPage = { items: Complaint[]; nextCursor: string | null };
export type Step = { kind: string; actorType: string; actorName: string | null; note: string | null; at: string };
export type Detail = { item: Complaint; description: string | null; timeline: Step[] };
export type Draft = { category: string; channel: string; description: string };
export const emptyDraft: Draft = { category: "", channel: "", description: "" };

export const isOpen = (status: string) => status === "new" || status === "in_progress" || status === "escalated";
export const levelLabel = (level: number) => `L${level}`;

/** The levels a complaint can still be escalated to (2 and 3 only, above its own). */
export const nextLevels = (level: number): number[] => [2, 3].filter((l) => l > level);
export const canAcknowledge = (c: Pick<Complaint, "status" | "acknowledgedAt">) => isOpen(c.status) && c.acknowledgedAt === null;

/** overdue: the level's deadline has passed; soon: within 6 hours; closed: nothing to watch. */
export function dueState(c: Pick<Complaint, "status" | "slaDueAt">, now: Date): "overdue" | "soon" | "ok" | "closed" {
  if (!isOpen(c.status)) return "closed";
  const ms = new Date(c.slaDueAt).getTime() - now.getTime();
  return ms < 0 ? "overdue" : ms < 6 * 3600_000 ? "soon" : "ok";
}

/** The first rule the desk form breaks, or null. The description is optional; the server enforces the same limits. */
export function draftProblem(d: Draft): "category" | "channel" | "description" | null {
  if (!(CATEGORIES as readonly string[]).includes(d.category)) return "category";
  if (!(DESK_CHANNELS as readonly string[]).includes(d.channel)) return "channel";
  if (d.description.trim().length > MAX_TEXT) return "description";
  return null;
}

export function toRequest(d: Draft): { category: string; channel: string; description?: string } {
  const text = d.description.trim();
  return { category: d.category, channel: d.channel, ...(text ? { description: text } : {}) };
}

/** The query for the queue: an empty filter is left out. */
export function queueQuery(status: string, level: string, cursor: string | null): string {
  const q = new URLSearchParams();
  if (status) q.set("status", status);
  if (level) q.set("level", level);
  if (cursor) q.set("cursor", cursor);
  const s = q.toString();
  return s ? `?${s}` : "";
}
