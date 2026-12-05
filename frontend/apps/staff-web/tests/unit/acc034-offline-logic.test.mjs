// ACC-034: the offline outbox logic. Run through the same loader as the other unit tests.
import test from "node:test";
import assert from "node:assert/strict";
import * as L from "../../app/(clinic)/arrivals/offline/offlineLogic.ts";

const op = (n, type = "check_in") => ({ opId: `op-${n}`, type, payload: {}, clientTime: "2026-01-01T00:00:00Z", meta: { label: `Pt ${n}`, provisionalToken: L.provisionalLabel(n) } });

test("provisional tokens are P-nn and count up within the day", () => {
  let b = L.newOutbox("t", "d", "2026-01-01");
  const toks = [];
  for (let i = 0; i < 3; i++) { const r = L.nextProvisional(b); b = r.box; toks.push(r.token); }
  assert.deepEqual(toks, ["P-01", "P-02", "P-03"]);
  assert.match(toks[0], L.PROVISIONAL_RE);
});

test("a new clinic day resets the counter and the copy but never drops pending ops", () => {
  let b = L.enqueue({ ...L.newOutbox("t", "d", "2026-01-01"), counter: 5, copy: { clinicDate: "2026-01-01", fetchedAt: "x", appointments: [], doctors: [] } }, op(1));
  const r = L.rollDay(b, "2026-01-02");
  assert.equal(r.counter, 0); assert.equal(r.copy, null); assert.equal(r.ops.length, 1);
  assert.equal(L.rollDay(b, "2026-01-01"), b);
});

test("batches are capped at 200, oldest first, and the wire form carries no device-only meta", () => {
  let b = L.newOutbox("t", "d", "2026-01-01");
  for (let i = 0; i < 250; i++) b = L.enqueue(b, op(i));
  const batch = L.batchOf(b);
  assert.equal(batch.length, 200); assert.equal(batch[0].opId, "op-0");
  assert.equal("meta" in L.wireOp(batch[0]), false);
});

test("answered ops leave the queue and become reconciliation lines; unanswered ops stay", () => {
  let b = L.newOutbox("t", "d", "2026-01-01");
  for (let i = 1; i <= 4; i++) b = L.enqueue(b, op(i));
  b = L.enqueue(b, op(5, "register"));
  const r = L.applyResults(b, [
    { opId: "op-1", outcome: "applied", realToken: 12 }, { opId: "op-2", outcome: "duplicate", realToken: 7 },
    { opId: "op-3", outcome: "rejected", error: "patient-not-registered" }, { opId: "op-5", outcome: "applied" }], "now");
  assert.deepEqual(r.ops.map((o) => o.opId), ["op-4"]);
  assert.deepEqual(r.outcomes.map((o) => o.opId), ["op-1", "op-2", "op-3"]); // an applied register op is plumbing, not a line
  assert.equal(r.outcomes[0].provisionalToken, "P-01"); assert.equal(r.outcomes[0].realToken, 12);
});

test("a rejected register op is shown with its reason", () => {
  const b = L.enqueue(L.newOutbox("t", "d", "2026-01-01"), op(1, "register"));
  assert.equal(L.applyResults(b, [{ opId: "op-1", outcome: "rejected", error: "invalid-payload" }], "now").outcomes.length, 1);
});

test("replaying the same answer twice changes nothing (idempotent client side)", () => {
  let b = L.enqueue(L.newOutbox("t", "d", "2026-01-01"), op(1));
  const res = [{ opId: "op-1", outcome: "applied", realToken: 3 }];
  const once = L.applyResults(b, res, "now");
  const twice = L.applyResults(once, res, "now");
  assert.deepEqual(twice, once);
});

test("outage simulation: 40 check-ins, one retry after a lost answer, zero lost and zero duplicates", () => {
  let b = L.newOutbox("t", "d", "2026-01-01");
  for (let i = 1; i <= 40; i++) { const r = L.nextProvisional(b); b = L.enqueue(r.box, op(i)); }
  const server = new Map(); let next = 1;
  const send = (ops) => ops.map((o) => { if (!server.has(o.opId)) server.set(o.opId, next++); return { opId: o.opId, outcome: "applied", realToken: server.get(o.opId) }; });
  send(L.batchOf(b)); // the answer was lost: the box still holds all 40
  const results = send(L.batchOf(b)); // retry
  b = L.applyResults(b, results, "now");
  assert.equal(b.ops.length, 0); assert.equal(b.outcomes.length, 40);
  assert.equal(new Set(b.outcomes.map((o) => o.realToken)).size, 40);
});
