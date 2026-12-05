// CLN-051: staged dental plan model (chart overlay, next stage, lab buckets).
import { test } from "node:test";
import assert from "node:assert/strict";
const m = await import("../../app/lib/dentalPlans.ts");

const st = (seq, o = {}) => ({ id: `s${seq}`, seq, name: `S${seq}`, teeth: [], plannedOn: null, actualOn: null, status: "planned", labPartner: null, labStatus: null, dueBackOn: null, wireChange: false, redeemed: false, missedAdjustment: false, overdue: false, ...o });
const plan = (stages, o = {}) => ({ id: "p", patientId: "x", kind: "implant", status: "active", estimateId: null, packageInstanceId: null, stages, ...o });

test("overlay lists open-stage teeth with their order, skips done stages and inactive plans", () => {
  const a = plan([st(1, { teeth: [36], status: "done" }), st(2, { teeth: [36, 37] }), st(3, { teeth: [36] })]);
  const b = plan([st(1, { teeth: [11] })], { status: "completed" });
  const o = m.chartOverlay([a, b]);
  assert.deepEqual(o.get(36), [2, 3]);
  assert.deepEqual(o.get(37), [2]);
  assert.equal(o.has(11), false);
});

test("next stage is the lowest open seq; none for a finished plan", () => {
  assert.equal(m.nextStage(plan([st(1, { status: "done" }), st(3), st(2)])).seq, 2);
  assert.equal(m.nextStage(plan([st(1)], { status: "completed" })), undefined);
});

test("progress counts done and skipped", () => {
  assert.deepEqual(m.progress(plan([st(1, { status: "done" }), st(2, { status: "skipped" }), st(3)])), { done: 2, total: 3 });
});

test("lab bucket trusts the server overdue flag, then compares dates", () => {
  assert.equal(m.labBucket({ overdue: true, dueBackOn: "2099-01-01" }, "2026-12-03"), "overdue");
  assert.equal(m.labBucket({ overdue: false, dueBackOn: "2026-12-03" }, "2026-12-03"), "today");
  assert.equal(m.labBucket({ overdue: false, dueBackOn: "2026-12-09" }, "2026-12-03"), "upcoming");
  assert.equal(m.labBucket({ overdue: false, dueBackOn: null }, "2026-12-03"), "none");
});

test("lab sort: overdue first, then soonest, undated last", () => {
  const r = m.sortLab([{ overdue: false, dueBackOn: null, k: "c" }, { overdue: false, dueBackOn: "2026-12-05", k: "b" }, { overdue: true, dueBackOn: "2026-12-09", k: "a" }]);
  assert.deepEqual(r.map((x) => x.k), ["a", "b", "c"]);
});

test("pending plans keep only active plans with open stages", () => {
  const r = m.pendingPlans([plan([st(1)]), plan([st(1, { status: "done" })]), plan([st(1)], { status: "completed" })]);
  assert.equal(r.length, 1);
});
