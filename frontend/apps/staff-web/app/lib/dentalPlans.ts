// CLN-051: pure model for staged dental plans (chart overlay, lab due-back buckets, progress, next stage). No React, no clock:
// callers pass the clinic's today (clinicTime.clinicToday) so these stay unit-testable.
export type PlanStage = {
  id: string; seq: number; name: string; teeth: number[]; plannedOn: string | null; actualOn: string | null;
  status: "planned" | "done" | "skipped"; labPartner: string | null; labStatus: string | null; dueBackOn: string | null;
  wireChange: boolean; redeemed: boolean; missedAdjustment: boolean; overdue: boolean;
};
export type DentalPlan = { id: string; patientId: string; kind: string; status: string; estimateId: string | null; packageInstanceId: string | null; stages: PlanStage[] };
export type LabItem = { planId: string; stageId: string; patientId: string; patientName: string | null; stageName: string; teeth: number[]; labPartner: string | null; labStatus: string | null; dueBackOn: string | null; overdue: boolean };

const open = (s: PlanStage) => s.status === "planned";

/** Tooth number -> stage order numbers (1-based seq) of every open stage of every active plan; drives the dashed outline + superscript. */
export function chartOverlay(plans: DentalPlan[]): Map<number, number[]> {
  const out = new Map<number, number[]>();
  for (const p of plans) {
    if (p.status !== "active") continue;
    for (const s of p.stages) {
      if (!open(s)) continue;
      for (const t of s.teeth) out.set(t, [...(out.get(t) ?? []), s.seq].sort((a, b) => a - b));
    }
  }
  return out;
}

/** The only stage that may be completed next: the lowest-seq open one (the server refuses out-of-order completion with 409). */
export function nextStage(plan: DentalPlan): PlanStage | undefined {
  return plan.status === "active" ? [...plan.stages].filter(open).sort((a, b) => a.seq - b.seq)[0] : undefined;
}

export function progress(plan: DentalPlan): { done: number; total: number } {
  return { done: plan.stages.filter((s) => s.status !== "planned").length, total: plan.stages.length };
}

export type LabBucket = "overdue" | "today" | "upcoming" | "none";
/** Lab due-back bucket for a list row; `overdue` is the server's flag (lab not received and past due), kept authoritative. */
export function labBucket(i: Pick<LabItem, "overdue" | "dueBackOn">, today: string): LabBucket {
  if (i.overdue) return "overdue";
  if (!i.dueBackOn) return "none";
  return i.dueBackOn === today ? "today" : i.dueBackOn < today ? "overdue" : "upcoming";
}

/** Overdue first, then soonest due-back; rows with no date last. */
export function sortLab<T extends Pick<LabItem, "overdue" | "dueBackOn">>(items: T[]): T[] {
  return [...items].sort((a, b) => Number(b.overdue) - Number(a.overdue) || (a.dueBackOn ?? "9999").localeCompare(b.dueBackOn ?? "9999"));
}

/** Plans that still have open work, for the my-day "pending plans" widget. */
export const pendingPlans = (plans: DentalPlan[]) => plans.filter((p) => p.status === "active" && p.stages.some(open));
