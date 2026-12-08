// PHL-015 / PHL-031: pure rules of the refill lane (no React, so node:test covers them).

import type { RefillRequest as ApiRefillRequest } from "@nabd/api-client/generated";

export type RefillStatus = "requested" | "approved" | "packed" | "collected" | "declined";
/** GET /pharmacy/refill-requests: the generated type, with the fields the lane reads made required and the status narrowed. */
export type RefillRequest = Omit<ApiRefillRequest, "status" | "id" | "selfServe" | "dueOn" | "createdAt"> &
  Required<Pick<ApiRefillRequest, "id" | "selfServe" | "dueOn" | "createdAt">> & { status: RefillStatus };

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
