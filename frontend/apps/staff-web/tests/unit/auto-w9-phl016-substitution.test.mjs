// PHL-016: the rules of substituting an equivalent on the dispense screen (consent + reason mandatory, body shape).
import { test } from "node:test";
import assert from "node:assert/strict";
const { rowsFrom, rowState, canDispense, dispenseBody, unresolved } = await import("../../app/components/setup/dispenseLogic.ts");

const short = { prescriptionItemId: "a", drugName: "Brand", sig: null, itemId: "brand", itemName: "Brand", chargeCode: "CB", prescribedQty: 10, remainingQty: 10, proposedQty: 10,
  packSize: null, unitPrice: 10, taxRatePercent: 12, inStock: false, batches: [], noSubstitution: false, substitutes: [{ itemId: "gen", chargeCode: "CG", name: "Generic", onHand: 25, price: 6 }] };

test("a substituted line is blocked until the consent tick and a reason are given, then the body carries the substitution", () => {
  const [r] = rowsFrom([short]);
  assert.equal(rowState(r), "out-of-stock");
  const e = short.substitutes[0];
  Object.assign(r, { itemId: e.itemId, itemName: e.name, chargeCode: e.chargeCode, inStock: true, sub: { consent: false, reason: "" } });
  assert.equal(rowState(r), "ready");
  assert.ok(unresolved(r));
  assert.equal(canDispense([r]), false);
  r.sub.consent = true;
  assert.equal(canDispense([r]), false); // reason still empty
  r.sub.reason = " Brand out of stock ";
  assert.ok(canDispense([r]));
  assert.deepEqual(dispenseBody("w1", [r]).lines[0].substitution, { consent: true, reason: "Brand out of stock" });
});

test("an ordinary line sends no substitution", () => {
  const [r] = rowsFrom([{ ...short, inStock: true, substitutes: [] }]);
  assert.equal("substitution" in dispenseBody("w1", [r]).lines[0], false);
});
