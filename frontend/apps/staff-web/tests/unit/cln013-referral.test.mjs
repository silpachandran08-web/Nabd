import test from "node:test";
import assert from "node:assert/strict";
import { canSubmitReferral, referErrorKey, referralBody } from "../../app/components/consult/referral/referral.ts";

const f = { departmentId: "d1", when: "today", urgent: false, reason: "  chest pain  " };

test("submit needs a department and a non-blank reason", () => {
  assert.equal(canSubmitReferral(f), true);
  assert.equal(canSubmitReferral({ ...f, departmentId: "" }), false);
  assert.equal(canSubmitReferral({ ...f, reason: "   " }), false);
});
test("body trims the reason and maps urgency, sending no doctor id", () => {
  assert.deepEqual(referralBody({ ...f, urgent: true }), { toDepartmentId: "d1", when: "today", urgency: "urgent", reason: "chest pain" });
});
test("errors map to the suggested-later and not-prescriber messages", () => {
  assert.equal(referErrorKey(409, { code: "NO_DOCTOR_ON_DUTY" }), "noDoctor");
  assert.equal(referErrorKey(403, { type: "https://x/problems/not-prescriber" }), "notPrescriber");
  assert.equal(referErrorKey(500, null), "failed");
});
