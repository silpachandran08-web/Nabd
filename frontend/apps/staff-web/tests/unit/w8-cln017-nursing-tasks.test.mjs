// CLN-017: the nursing task rules: who sees which control, how a row looks, the doctor's task helpers.
import { test } from "node:test";
import assert from "node:assert/strict";
const M = await import("../../app/components/nursing/tasksModel.ts");
const D = await import("../../app/components/consult/nurseTasks.ts");

const task = (x = {}) => ({ id: "t", status: "open", overdue: false, escalated: false, acknowledgedBy: null, acknowledgedByName: null, ...x });

test("an open task offers acknowledge and decline, never complete", () => {
  assert.deepEqual(M.taskActions(task(), "anita", true), { acknowledge: true, complete: false, decline: true });
});

test("only the nurse who has the task can complete it; others see no controls (absent)", () => {
  const taken = task({ status: "acknowledged", acknowledgedBy: "anita", acknowledgedByName: "Anita" });
  assert.deepEqual(M.taskActions(taken, "anita", true), { acknowledge: false, complete: true, decline: true });
  assert.deepEqual(M.taskActions(taken, "bela", true), { acknowledge: false, complete: false, decline: false });
});

test("without nursing:edit no control shows", () => {
  assert.deepEqual(M.taskActions(task(), "anita", false), { acknowledge: false, complete: false, decline: false });
});

test("the row names who has it, and overdue or escalated rows are red", () => {
  assert.deepEqual(M.taskLook(task({ status: "acknowledged", acknowledgedByName: "Anita" })), { tone: "info", label: "Anita has it" });
  assert.equal(M.taskLook(task({ overdue: true })).tone, "danger");
  assert.deepEqual(M.taskLook(task({ overdue: true, escalated: true })), { tone: "danger", label: "Escalated" });
  assert.equal(M.taskLook(task({ status: "declined" })).tone, "danger");
  assert.equal(M.taskLook(task({ status: "done" })).tone, "ok");
});

test("doctor helpers: due time, declined tasks sort first", () => {
  assert.equal(D.dueAtIso(Date.parse("2026-12-04T10:00:00Z"), 10), "2026-12-04T10:10:00.000Z");
  assert.deepEqual(D.sortVisitTasks([{ status: "done" }, { status: "open" }, { status: "declined" }]).map((t) => t.status), ["declined", "open", "done"]);
  assert.deepEqual(D.TASK_TEMPLATES, ["dressing", "injection", "callBack", "ecg"]);
});
