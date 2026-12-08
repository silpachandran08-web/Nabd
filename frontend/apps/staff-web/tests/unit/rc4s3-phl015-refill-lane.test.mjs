// PHL-015: the refill lane's rules. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { inLane, nextAction } from "../../app/(clinic)/pharmacy/refills/refillLane.ts";

test("a self-serve request goes straight to packed; a restricted one needs approval first", () => {
  assert.equal(nextAction({ status: "requested", selfServe: true }), "packed");
  assert.equal(nextAction({ status: "requested", selfServe: false }), "approve");
  assert.equal(nextAction({ status: "approved", selfServe: false }), "packed");
});

test("packed, collected and declined have no next step", () => {
  for (const status of ["packed", "collected", "declined"]) assert.equal(nextAction({ status, selfServe: true }), null);
});

test("lanes group by status", () => {
  const rs = [{ id: "a", status: "requested" }, { id: "b", status: "packed" }, { id: "c", status: "requested" }];
  assert.deepEqual(inLane(rs, "requested").map((r) => r.id), ["a", "c"]);
  assert.deepEqual(inLane(rs, "approved"), []);
});
