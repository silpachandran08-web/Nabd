// CLN-017: pure rules of the nursing task lists (GET /v1/nursing/tasks). The server decides who may act; these rules only choose which
// controls to show (absent, not disabled) and how a row looks.
export type NursingTask = {
  id: string; patientId: string; patientName: string; queueEntryId: string | null; assigneeStaffId: string | null; assigneeRole: string | null;
  title: string; details: string | null; dueAt: string; status: "open" | "acknowledged" | "done" | "declined" | "cancelled"; overdue: boolean; escalated: boolean;
  acknowledgedBy: string | null; acknowledgedByName: string | null; completedAt: string | null; completionNote: string | null; declineReason: string | null;
};

export type NursingTaskList = { items: NursingTask[] };

export type TaskActions = { acknowledge: boolean; complete: boolean; decline: boolean };

/** Anita sees 'Acknowledge' and 'Decline' on an open task; only the nurse who has it sees 'Complete'. */
export function taskActions(t: NursingTask, me: string | null, mayEdit: boolean): TaskActions {
  const mine = !!me && t.acknowledgedBy === me;
  return {
    acknowledge: mayEdit && t.status === "open",
    complete: mayEdit && t.status === "acknowledged" && mine,
    decline: mayEdit && (t.status === "open" || (t.status === "acknowledged" && mine)),
  };
}

export type TaskLook = { tone: "danger" | "warn" | "ok" | "info" | "neutral"; label: string };

/** Overdue and escalated rows are red; a taken task names who has it. */
export function taskLook(t: NursingTask): TaskLook {
  if (t.status === "done") return { tone: "ok", label: "Done" };
  if (t.status === "declined") return { tone: "danger", label: "Declined" };
  if (t.status === "cancelled") return { tone: "neutral", label: "Cancelled" };
  if (t.escalated) return { tone: "danger", label: "Escalated" };
  if (t.status === "acknowledged") return { tone: t.overdue ? "danger" : "info", label: `${t.acknowledgedByName ?? "A nurse"} has it` };
  return t.overdue ? { tone: "danger", label: "Overdue" } : { tone: "warn", label: "Open" };
}
