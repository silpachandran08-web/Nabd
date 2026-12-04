// CLN-017: pure helpers of the doctor's 'Task for nurse' card. Template ids map to catalogue strings (consult.nurseTasks.template.*); the clinic's nurse role
// is the built-in 'Nurse' until a role picker exists.
export const TASK_TEMPLATES = ["dressing", "injection", "callBack", "ecg"] as const;
export type TaskTemplate = (typeof TASK_TEMPLATES)[number];
export const DUE_CHOICES = [10, 30, 60] as const;
export const NURSE_ROLE = "Nurse";

export function dueAtIso(now: number, minutes: number): string {
  return new Date(now + minutes * 60_000).toISOString();
}

export type VisitTask = { id: string; title: string; status: "open" | "acknowledged" | "done" | "declined" | "cancelled"; acknowledgedByName: string | null; completionNote: string | null; declineReason: string | null };

/** Declined tasks first (the doctor must act), then open, then finished. */
export function sortVisitTasks(tasks: VisitTask[]): VisitTask[] {
  const rank = { declined: 0, open: 1, acknowledged: 2, done: 3, cancelled: 4 } as const;
  return [...tasks].sort((a, b) => rank[a.status] - rank[b.status]);
}
