// PHL-054: the pure rules of the QC tab. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { chartModel, correctiveProblem, entryProblem, runBody, runSummary, yOf, ruleText } from "../../app/lib/labQc.ts";

test("yOf puts the mean in the middle and clamps at 4 SD", () => {
  assert.equal(yOf(0, 200), 100);
  assert.equal(yOf(4, 200), 0);
  assert.equal(yOf(9, 200), 0);
  assert.equal(yOf(-2, 200), 150);
});
test("chartModel keeps one level and marks the status", () => {
  const pts = [{ runId: "a", level: 1, z: 0, value: 1, rules: [], status: "accept" }, { runId: "b", level: 2, z: 1, value: 2, rules: [], status: "accept" }, { runId: "c", level: 1, z: 2.4, value: 3, rules: ["2-2s"], status: "reject" }];
  const m = chartModel(pts, 1, 100, 200);
  assert.deepEqual(m.map((p) => p.runId), ["a", "c"]);
  assert.equal(m[0].x, 0); assert.equal(m[1].x, 100); assert.equal(m[1].status, "reject");
});
test("entry problems are said in words and the body drops blanks", () => {
  assert.match(entryProblem("", []), /lot/);
  assert.match(entryProblem("l", [{ testId: "t", level: 1, value: " " }]), /at least one/);
  assert.match(entryProblem("l", [{ testId: "t", level: 1, value: "abc" }]), /not a number/);
  assert.equal(entryProblem("l", [{ testId: "t", level: 1, value: "104.5" }]), null);
  assert.deepEqual(runBody("l", [{ testId: "t", level: 1, value: "104.5" }, { testId: "t", level: 2, value: "" }]), { lotId: "l", results: [{ testId: "t", level: 1, value: 104.5 }] });
});
test("run summary shows the rejection first and names the rule", () => {
  assert.equal(runSummary([{ testId: "t", status: "reject", rule: "2-2s", rules: ["2-2s"] }]).tone, "error");
  assert.match(runSummary([{ testId: "t", status: "reject", rule: "2-2s", rules: [] }]).text, /2-2s/);
  assert.equal(runSummary([{ testId: "t", status: "warn", rules: ["1-2s"] }]).tone, "warn");
  assert.equal(runSummary([{ testId: "t", status: "accept", rules: [] }]).tone, "ok");
});
test("corrective action needs text; rules are explained", () => {
  assert.ok(correctiveProblem("  "));
  assert.equal(correctiveProblem("recalibrated"), null);
  assert.match(ruleText("2-2s"), /systematic/);
});
