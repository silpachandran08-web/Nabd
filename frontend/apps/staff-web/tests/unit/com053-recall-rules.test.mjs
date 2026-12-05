// COM-053: the recall-rules editor's draft rules and the request built from it.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { draftProblem, toRequest, toDraft, EMPTY_DRAFT, refOf } = await import("../../app/components/growth/recallRules.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");

const charge = { ...EMPTY_DRAFT, name: "Scaling", ref: "Scaling", intervalDays: "183" };

test("a treatment rule needs a name, a charge code and 1 to 730 days", () => {
  assert.equal(draftProblem(charge), null);
  assert.equal(draftProblem({ ...charge, name: " " }), "name");
  assert.equal(draftProblem({ ...charge, ref: "" }), "ref");
  assert.equal(draftProblem({ ...charge, intervalDays: "" }), "interval");
  assert.equal(draftProblem({ ...charge, intervalDays: "731" }), "interval");
  assert.equal(draftProblem({ ...charge, callbackAfterDays: "0" }), "callback");
  assert.equal(draftProblem({ ...charge, maxMessages: "11" }), "max");
});

test("a register or vaccine rule may leave the condition / dose and the interval empty (the date comes from the source)", () => {
  assert.equal(draftProblem({ ...EMPTY_DRAFT, name: "Register", type: "chronic_condition" }), null);
  assert.equal(draftProblem({ ...EMPTY_DRAFT, name: "Vaccines", type: "vaccine", intervalDays: "x" }), "interval");
});

test("the request nests the reference under the trigger type, and omits an empty interval", () => {
  assert.deepEqual(toRequest(charge), { name: "Scaling", trigger: { type: "charge", chargeCode: "Scaling" }, intervalDays: 183, callbackAfterDays: 7, maxMessages: 2 });
  assert.deepEqual(toRequest({ ...EMPTY_DRAFT, name: "BP", type: "chronic_condition", ref: " Hypertension " }).trigger, { type: "chronic_condition", condition: "Hypertension" });
  assert.equal("intervalDays" in toRequest({ ...EMPTY_DRAFT, name: "V", type: "vaccine" }), false);
});

test("editing a rule starts from its own values", () => {
  const r = { id: "1", name: "Acne", specialty: "DERM", trigger: { type: "charge", chargeCode: "Acne review" }, intervalDays: 28, callbackAfterDays: 7, maxMessages: 2, purpose: "recall_due", active: true };
  assert.equal(refOf(r), "Acne review");
  assert.deepEqual(toDraft(r), { name: "Acne", type: "charge", ref: "Acne review", intervalDays: "28", callbackAfterDays: "7", maxMessages: "2" });
});

test("the panel hides write controls without setup:edit and the growth page gates on setup:view", () => {
  const panel = src("components/growth/RecallRulesPanel.tsx");
  assert.match(panel, /const canEdit = can\("setup:edit"\)/);
  assert.equal((panel.match(/\{canEdit && /g) ?? []).length >= 3, true);
  assert.match(src("(clinic)/growth/page.tsx"), /can\("setup:view"\)/);
});
