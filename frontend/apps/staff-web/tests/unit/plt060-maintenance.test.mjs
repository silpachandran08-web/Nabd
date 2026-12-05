// PLT-060: banner phase and selection.
import { test } from "node:test";
import assert from "node:assert/strict";
const { phaseAt, pickNotice } = await import("../../app/lib/maintenance.ts");

const T = Date.parse("2026-12-10T18:00:00Z");
const n = (id, s, e) => ({ windowId: id, startsAt: new Date(T + s * 60000).toISOString(), endsAt: new Date(T + e * 60000).toISOString(), phase: "announced" });

test("phase moves announced, imminent (1 h), in progress, over", () => {
  const w = n("a", 0, 120);
  assert.equal(phaseAt(w, T - 61 * 60000), "announced");
  assert.equal(phaseAt(w, T - 60 * 60000), "imminent");
  assert.equal(phaseAt(w, T), "in_progress");
  assert.equal(phaseAt(w, T + 120 * 60000), "over");
});

test("running window wins, then the soonest; finished ones drop out; none gives null", () => {
  const now = T + 10 * 60000;
  assert.equal(pickNotice([n("later", 600, 700), n("run", 0, 60)], now).windowId, "run");
  assert.equal(pickNotice([n("far", 900, 960), n("soon", 300, 360)], now).windowId, "soon");
  assert.equal(pickNotice([n("done", -100, -50)], now), null);
  assert.equal(pickNotice(undefined, now), null);
});
