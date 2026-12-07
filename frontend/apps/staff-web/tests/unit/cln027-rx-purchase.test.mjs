// CLN-027: badge text beside last medicines.
import { test } from "node:test";
import assert from "node:assert/strict";
const { purchaseLabel } = await import("../../app/lib/rxPurchase.ts");

test("the badge names how much was bought and where", () => {
  assert.equal(purchaseLabel({ bought: "some", where: "other_pharmacy" }), "Bought: some, other pharmacy");
  assert.equal(purchaseLabel({ bought: "all", where: "this_clinic" }), "Bought: all, this clinic");
  assert.equal(purchaseLabel({ bought: "none", where: null }), "Bought: none");
});

test("no answer, or an unknown value, shows nothing", () => {
  assert.equal(purchaseLabel(null), "");
  assert.equal(purchaseLabel(undefined), "");
  assert.equal(purchaseLabel({ bought: "maybe" }), "");
});
