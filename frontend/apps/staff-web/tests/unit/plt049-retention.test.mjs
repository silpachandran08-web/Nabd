// PLT-049: retention panel rules (state of a policy, open holds, error wording, what still waits on the DPO).
import { test } from "node:test";
import assert from "node:assert/strict";
import { loadProblem, openHolds, policyState, waitingOnDpo } from "../../app/(clinic)/compliance/retentionRules.ts";

const p = (o) => ({ market: "IN", dataClass: "clinical_opd", retentionPeriod: "3 years", floorPeriod: "3 years", action: "anonymise", triggerEvent: "last_visit", legalBasis: "x", needsLegalCheck: true, confirmed: false, ...o });

test("a policy without a period is 'not set', never active, even if confirmed", () => {
  assert.equal(policyState(p({ retentionPeriod: null })), "notSet");
  assert.equal(policyState(p({ retentionPeriod: null, confirmed: true })), "notSet");
});

test("a stated period waits for the DPO until confirmed; only confirmed is in force", () => {
  assert.equal(policyState(p({})), "needsCheck");
  assert.equal(policyState(p({ needsLegalCheck: false })), "pendingConfirm");
  assert.equal(policyState(p({ confirmed: true })), "active");
});

test("the banner counts every policy that is not in force", () => {
  assert.equal(waitingOnDpo([p({}), p({ retentionPeriod: null }), p({ confirmed: true })]), 2);
  assert.equal(waitingOnDpo([]), 0);
});

test("only unreleased holds are listed", () => {
  const h = (id, releasedAt) => ({ id, scope: "patient", patientId: null, placedAt: "2026-01-01T00:00:00Z", placedBy: "s", releasedAt });
  assert.deepEqual(openHolds([h("a", null), h("b", "2026-02-01T00:00:00Z")]).map((x) => x.id), ["a"]);
});

test("403 reads as forbidden, anything else as a load problem", () => {
  assert.equal(loadProblem(403), "forbidden");
  assert.equal(loadProblem(500), "loadError");
  assert.equal(loadProblem(0), "loadError");
});
