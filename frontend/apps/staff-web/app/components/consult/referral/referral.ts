// CLN-013: the refer command's request and its error mapping, kept apart from the dialog so they are unit-tested.
export type ReferWhen = "today" | "later";
export type ReferForm = { departmentId: string; when: ReferWhen; urgent: boolean; reason: string };
export type ReferResult = { referralId: string; documentId: string; newQueueEntryId: string | null; tokenNumber: number | null };
export type IncomingReferral = {
  referralId: string; fromQueueEntryId: string; reason: string; urgency: "routine" | "urgent";
  document: { id: string; status: string; body: Record<string, string> };
};

export const REFERRAL_REASON_MAX = 4000;

export function canSubmitReferral(f: ReferForm): boolean {
  return !!f.departmentId && f.reason.trim().length > 0 && f.reason.length <= REFERRAL_REASON_MAX;
}

/** Body of POST /clinical/visits/{id}/referrals. The server picks the on-duty doctor, so no doctor id is sent. */
export function referralBody(f: ReferForm) {
  return { toDepartmentId: f.departmentId, when: f.when, urgency: f.urgent ? "urgent" : "routine", reason: f.reason.trim() };
}

export type ReferErrorKey = "noDoctor" | "notPrescriber" | "failed";
/** Problem+JSON from the server: 409 NO_DOCTOR_ON_DUTY suggests "later"; 403 not-prescriber. */
export function referErrorKey(status: number, problem: { code?: string; type?: string } | null): ReferErrorKey {
  if (status === 409 && problem?.code === "NO_DOCTOR_ON_DUTY") return "noDoctor";
  if (status === 403 && (problem?.type ?? "").includes("not-prescriber")) return "notPrescriber";
  return "failed";
}
