import test from "node:test";
import assert from "node:assert/strict";
import { batchExpired, canDispense, dispenseBody, pickable, rowsFrom, unresolved } from "../../app/components/setup/dispenseLogic.ts";

const line = { prescriptionItemId: "rx1", drugName: "X", sig: null, itemId: "i1", itemName: "X", chargeCode: "X1", prescribedQty: 10, remainingQty: 10, proposedQty: 10, packSize: null, unitPrice: 1, taxRatePercent: 0, inStock: true, batches: [] };
const today = "2026-12-04";

test("an expired batch is locked and never pickable; a short or inactive one is not pickable either", () => {
  const exp = { batchId: "b1", batchNo: "E", expiryDate: "2026-12-03", qtyOnHand: 50, status: "active" };
  assert.equal(batchExpired(exp, today), true);
  assert.equal(pickable(exp, today, 5), false);
  assert.equal(pickable({ ...exp, expiryDate: "2026-12-04" }, today, 5), true); // sellable through its expiry date
  assert.equal(pickable({ ...exp, expiryDate: "2027-01-01", qtyOnHand: 4 }, today, 5), false);
  assert.equal(pickable({ ...exp, expiryDate: "2027-01-01", status: "quarantined" }, today, 5), false);
});

test("a hand-picked batch needs a reason before Dispense is on, and goes in the body with it", () => {
  const [r] = rowsFrom([line]);
  assert.equal(canDispense([r]), true);
  assert.deepEqual(dispenseBody("e1", [r]).lines[0].batchPicks, undefined);
  const picked = { ...r, pick: { batchId: "b2", label: "B2", reason: "  " } };
  assert.equal(unresolved(picked), true);
  assert.equal(canDispense([picked]), false);
  const ok = { ...picked, pick: { ...picked.pick, reason: " longer-dated pack " } };
  assert.equal(canDispense([ok]), true);
  const l = dispenseBody("e1", [ok]).lines[0];
  assert.deepEqual(l.batchPicks, [{ batchId: "b2", qty: 10 }]);
  assert.equal(l.fefoOverrideReason, "longer-dated pack");
});
