// IDC-022: the correction diff, who can submit, which requests the desk can resolve, the error keys, the strings in en and hi.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { canResolveCorrection, canSubmitCorrection, correctionChanges, correctionProblem } from "../../app/(clinic)/compliance/privacyRules.ts";

const msgs = (loc) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${loc}/common.json`, import.meta.url), "utf8")).privacyRequests.correction;
const cur = { name: "Asha Rao", dob: "1990-05-17", gender: "other", address: "1 Test Street" };

test("only edited fields are in the diff; a blank name is ignored, a blank address clears it", () => {
  assert.deepEqual(correctionChanges(cur, { ...cur, dob: "1991-06-18" }), { dob: "1991-06-18" });
  assert.deepEqual(correctionChanges(cur, cur), {});
  assert.deepEqual(correctionChanges(cur, { ...cur, name: " " }), {});
  assert.deepEqual(correctionChanges(cur, { ...cur, address: "" }), { address: "" });
});

test("apply needs a change and the ID check; refuse needs a reason", () => {
  assert.equal(canSubmitCorrection("apply", { dob: "1991-06-18" }, true, ""), true);
  assert.equal(canSubmitCorrection("apply", { dob: "1991-06-18" }, false, ""), false);
  assert.equal(canSubmitCorrection("apply", {}, true, ""), false);
  assert.equal(canSubmitCorrection("refuse", {}, false, "  "), false);
  assert.equal(canSubmitCorrection("refuse", {}, false, "Record matches the ID"), true);
});

test("only an open correction that is not with a clinician can be resolved here", () => {
  assert.equal(canResolveCorrection({ type: "correction", status: "received" }), true);
  assert.equal(canResolveCorrection({ type: "correction", status: "in_progress" }), false);
  assert.equal(canResolveCorrection({ type: "correction", status: "completed" }), false);
  assert.equal(canResolveCorrection({ type: "erasure", status: "received" }), false);
});

test("error keys follow the server's code, then the status, and exist in en and hi", () => {
  assert.equal(correctionProblem(409, "ALREADY_CLOSED"), "closed");
  assert.equal(correctionProblem(409, "INVALID_STATE"), "invalidState");
  assert.equal(correctionProblem(403, "STEP_UP_REQUIRED"), "stepUp");
  assert.equal(correctionProblem(400), "validation");
  assert.equal(correctionProblem(403), "forbidden");
  assert.equal(correctionProblem(0), "generic");
  for (const loc of ["en", "hi"]) for (const k of ["closed", "invalidState", "stepUp", "forbidden", "validation", "generic"]) assert.ok(msgs(loc).problem[k], `${loc} ${k}`);
});
