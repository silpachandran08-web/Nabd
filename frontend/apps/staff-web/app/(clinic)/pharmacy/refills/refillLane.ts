// PHL-015 / PHL-031: pure rules of the refill lane (no React, so node:test covers them).

export type RefillStatus = "requested" | "approved" | "packed" | "collected" | "declined";
/** GET /pharmacy/refill-requests (only what the lane reads; the generated client has no type for it until it is regenerated). */
export type RefillRequest = { id: string; patientName?: string | null; status: RefillStatus; selfServe: boolean; dueOn: string; createdAt: string };

export const LANES: { status: RefillStatus; title: string }[] = [
  { status: "requested", title: "Requested" },
  { status: "approved", title: "Approved" },
  { status: "packed", title: "Packed, ready for pickup" },
];

export type RefillAction = "approve" | "packed";

/** The next step the desk can take: a restricted class needs a pharmacist's approval before it is packed (the server enforces it too). */
export function nextAction(r: Pick<RefillRequest, "status" | "selfServe">): RefillAction | null {
  if (r.status === "requested") return r.selfServe ? "packed" : "approve";
  return r.status === "approved" ? "packed" : null;
}

export const ACTION_LABEL: Record<RefillAction, string> = { approve: "Approve", packed: "Mark packed" };

export const inLane = (rs: readonly RefillRequest[], status: RefillStatus): RefillRequest[] => rs.filter((r) => r.status === status);
