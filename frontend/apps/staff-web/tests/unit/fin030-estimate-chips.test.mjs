// FIN-030: estimate chips at checkout.
import { test } from "node:test";
import assert from "node:assert/strict";
const { visibleChips, chipLine } = await import("../../app/lib/estimateChips.ts");

const chip = (id) => ({ estimateItemId: id, estimateNumber: "EST-0012", chargeCode: "XRAY", description: "X-ray", quantity: 2, unitPriceMinor: 100000, currency: "INR" });

test("an item already on the bill is not offered again", () => {
  assert.deepEqual(visibleChips([chip("a"), chip("b")], [{ estimateItemId: "a" }, {}]).map((c) => c.estimateItemId), ["b"]);
});
test("the line carries the estimate item and the per-unit estimate price", () => {
  const l = chipLine(chip("a"), 10);
  assert.equal(l.estimateItemId, "a");
  assert.equal(l.unitPrice, 1000); // server already sends the per-unit price
  assert.equal(l.quantity, 2);
});
