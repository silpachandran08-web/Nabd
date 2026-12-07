// CLN-048: the session form rules (settings, grade, next due, fluence reason) and the catalogue form rules.
import { test } from "node:test";
import assert from "node:assert/strict";
const m = await import("../../app/lib/procedures.ts");

const fields = [
  { key: "peelType", label: "Peel type", required: true, type: "string" },
  { key: "concentrationPercent", label: "Concentration", required: true, type: "number", unit: "%" },
  { key: "passes", label: "Passes", required: false, type: "integer" },
];
const ok = { ...m.EMPTY_SESSION, procedureId: "p1", values: { peelType: "Glycolic", concentrationPercent: "35" }, grade: "1" };

test("a complete draft has no problem", () => assert.equal(m.sessionProblem(ok, fields, "v1"), null));
test("no visit, no procedure", () => {
  assert.equal(m.sessionProblem(ok, fields, null), "needVisit");
  assert.equal(m.sessionProblem({ ...ok, procedureId: "" }, fields, "v1"), "pickProcedure");
});
test("required settings, numeric and integer types", () => {
  assert.equal(m.sessionProblem({ ...ok, values: { peelType: "Glycolic" } }, fields, "v1"), "fieldRequired");
  assert.equal(m.sessionProblem({ ...ok, values: { ...ok.values, concentrationPercent: "abc" } }, fields, "v1"), "fieldNumber");
  assert.equal(m.sessionProblem({ ...ok, values: { ...ok.values, passes: "1.5" } }, fields, "v1"), "fieldNumber");
});
test("reaction grade 0 to 4 is required; next due 1 to 730 days when given", () => {
  assert.equal(m.sessionProblem({ ...ok, grade: "" }, fields, "v1"), "gradeRequired");
  assert.equal(m.sessionProblem({ ...ok, grade: "5" }, fields, "v1"), "gradeRequired");
  assert.equal(m.sessionProblem({ ...ok, grade: "0" }, fields, "v1"), null);
  assert.equal(m.sessionProblem({ ...ok, nextDue: "0" }, fields, "v1"), "nextDueRange");
  assert.equal(m.sessionProblem({ ...ok, nextDue: "731" }, fields, "v1"), "nextDueRange");
  assert.equal(m.sessionProblem({ ...ok, nextDue: "28" }, fields, "v1"), null);
});
test("the body carries numbers as numbers, skips empty settings, and the reason only when the server asked", () => {
  const d = { ...ok, values: { ...ok.values, passes: "" }, nextDue: "28", reason: " tolerated before " };
  assert.deepEqual(m.sessionBody(d, fields, "v1", false), { queueEntryId: "v1", procedureId: "p1", settings: { peelType: "Glycolic", concentrationPercent: 35 }, reactionGrade: 1, nextDueInDays: 28 });
  assert.equal(m.sessionBody(d, fields, "v1", true).warningReason, "tolerated before");
});
test("only the fluence-above-ceiling answer opens the reason box", () => {
  assert.equal(m.asksForReason({ code: "FLUENCE_ABOVE_THRESHOLD" }), true);
  assert.equal(m.asksForReason({ code: "SETTINGS_INVALID" }), false);
  assert.equal(m.asksForReason(undefined), false);
});
test("catalogue form: name and charge code needed; unknown kind reads as other", () => {
  assert.equal(m.itemProblem(m.EMPTY_ITEM), "nameRequired");
  assert.equal(m.itemProblem({ ...m.EMPTY_ITEM, name: "Peel" }), "chargeRequired");
  assert.equal(m.itemProblem({ ...m.EMPTY_ITEM, name: "Peel", chargeCode: "PEEL" }), null);
  assert.equal(m.kindOf({ kind: "weird" }), "other");
  assert.deepEqual(m.itemDraft({ name: "P", chargeCode: "C", kind: "laser", postCare: null }), { name: "P", chargeCode: "C", kind: "laser", preCare: "", postCare: "" });
});
