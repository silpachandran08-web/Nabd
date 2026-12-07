// W7 QA-A: ACC-041 event mapping, COM-006 tick, ACC-011 token label. Pure, no node_modules.
import { test } from "node:test";
import assert from "node:assert/strict";
import { resourcesFor, createApplier } from "../../../../packages/api-client/sse/patch.ts";
import { reminderTick, sessionTokenLabel } from "../../app/(clinic)/schedule/confirmationChip.ts";

test("FE-01 confirmed.v1 refreshes schedule+queue+requests; unversioned form too", () => {
  const want = ["booking-requests", "schedule", "queue"];
  assert.deepEqual(resourcesFor("scheduling.appointment.confirmed.v1"), want);
  assert.deepEqual(resourcesFor("scheduling.appointment.confirmed"), want);
  assert.deepEqual(resourcesFor("scheduling.appointment.confirmed.v12"), want);
});
test("FE-02 near-miss types do not hit the confirmed branch", () => {
  assert.deepEqual(resourcesFor("scheduling.appointment.confirmed_late.v1"), ["booking-requests"]);
  assert.deepEqual(resourcesFor("scheduling.appointment.cancelled.v1"), ["booking-requests"]);
  assert.deepEqual(resourcesFor("unknown.type.v1"), []);
  assert.deepEqual(resourcesFor(""), []);
});
test("FE-03 applier invalidates schedule once per confirmed event, ignores a stale version", () => {
  const hits = [];
  const cache = { getQueriesData: () => [], setQueryData() {}, invalidateQueries: (f) => hits.push(f.queryKey.at(-1)) };
  const apply = createApplier(cache, (r) => ["t", "x", r]);
  apply({ event: "delta", data: { type: "scheduling.appointment.confirmed.v1", id: "a1", v: 2 } });
  assert.deepEqual(hits.sort(), ["booking-requests", "queue", "schedule"]);
  hits.length = 0;
  assert.deepEqual(apply({ event: "delta", data: { type: "scheduling.appointment.confirmed.v1", id: "a1", v: 1 } }), []);
  assert.equal(hits.length, 0);
  apply({ event: "delta", data: { type: "scheduling.appointment.confirmed.v1", id: "a2", v: 1 } }); // other entity applies
  assert.ok(hits.includes("schedule"));
});
test("FE-04 reminder tick for every status; none for arrived/other states or no reminder", () => {
  for (const s of ["sent", "delivered", "read", "failed", "blocked", "cancelled", "expired", "queued", "weird"]) assert.ok(reminderTick(s, "scheduled"), s);
  assert.equal(reminderTick("", "scheduled"), null);
  for (const st of ["arrived", "waiting", "no_show", "cancelled", "completed"]) assert.equal(reminderTick("read", st), null, st);
});
test("FE-05 token label boundaries", () => {
  assert.equal(sessionTokenLabel("token", 0), "Token 0");
  assert.equal(sessionTokenLabel("token", 1), "Token 1");
  assert.equal(sessionTokenLabel("hybrid", 3), null);
  assert.equal(sessionTokenLabel(undefined, undefined), null);
});
