// PHL-024 register balance rules. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";

const r = await import("../../app/lib/registers.ts");

test("only the NDPS, SFDA, MOHAP/DHA and MOPH registers are witness registers", () => {
  for (const t of ["IN_NDPS", "SA_CONTROLLED", "AE_CD", "QA_CD"]) assert.equal(r.isWitnessType(t), true);
  for (const t of ["IN_H1", "IN_X", "SA_SEMI_CONTROLLED", "AE_SCD"]) assert.equal(r.isWitnessType(t), false);
});

test("a batch that differs, or carries an open flag, is a mismatch until resolved", () => {
  const rows = [
    { itemId: "a", batchId: "1", registerBalance: 5, onHand: 5, matches: true },
    { itemId: "a", batchId: "2", registerBalance: 5, onHand: 7, matches: false, flagId: "f1" },
    { itemId: "a", batchId: "3", registerBalance: 4, onHand: 4, matches: true, flagId: "f2" },
  ];
  assert.deepEqual(r.mismatches(rows).map((x) => x.batchId), ["2", "3"]);
});

test("the quantity of a witness register is not a correctable field; the others keep it", () => {
  assert.equal(r.correctableFor("IN_NDPS").some((c) => c.field === "qty"), false);
  assert.equal(r.correctableFor("IN_H1").some((c) => c.field === "qty"), true);
});

test("a witness register correction needs the second signer's name and PIN", () => {
  assert.ok(r.witnessProblem("IN_NDPS", { approverStaffId: "", approverPin: "" }));
  assert.ok(r.witnessProblem("QA_CD", { approverStaffId: "s", approverPin: "" }));
  assert.equal(r.witnessProblem("AE_CD", { approverStaffId: "s", approverPin: "1234" }), null);
  assert.equal(r.witnessProblem("IN_H1", { approverStaffId: "", approverPin: "" }), null);
});

test("a lost controlled drug needs the loss report reference; other write-offs do not", () => {
  assert.ok(r.lossReportProblem("lost", true, "  "));
  assert.equal(r.lossReportProblem("lost", true, "NCB-114"), null);
  assert.equal(r.lossReportProblem("destroyed", true, ""), null);
  assert.equal(r.lossReportProblem("lost", false, ""), null);
});
