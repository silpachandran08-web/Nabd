// PHL-014: the rules of the one-action dispense screen (choose item, not dispensed, request body).
import { test } from "node:test";
import assert from "node:assert/strict";
const { rowsFrom, rowState, canDispense, dispenseBody, quoteLines, batchChip } = await import("../../app/components/setup/dispenseLogic.ts");

const line = (id, over = {}) => ({
  prescriptionItemId: id, drugName: "Drug " + id, sig: "1 tab BD x 5 days", itemId: "item-" + id, itemName: "Item " + id, chargeCode: "C" + id,
  prescribedQty: 10, remainingQty: 10, proposedQty: 10, packSize: 10, unitPrice: 10, taxRatePercent: 12, inStock: true,
  batches: [{ batchId: "b1", batchNo: "B123", expiryDate: "2027-03-31", qty: 10 }], ...over,
});

test("a mapped, in-stock Rx is ready and dispensable with the proposed quantity", () => {
  const rows = rowsFrom([line("a"), line("b")]);
  assert.ok(rows.every((r) => rowState(r) === "ready" && r.qty === 10));
  assert.ok(canDispense(rows));
  assert.deepEqual(dispenseBody("w1", rows).lines.map((l) => l.qty), [10, 10]);
});

test("a line with no item is 'choose' and blocks Dispense until it is resolved or marked not dispensed", () => {
  const rows = rowsFrom([line("a"), line("b", { itemId: null, itemName: null, chargeCode: null, proposedQty: null, inStock: false })]);
  assert.equal(rowState(rows[1]), "choose");
  assert.equal(canDispense(rows), false);
  rows[1].skip = true; // marked, but no reason yet
  assert.equal(canDispense(rows), false);
  rows[1].reason = "patient has it";
  assert.ok(canDispense(rows));
  assert.deepEqual(dispenseBody("w1", rows).lines[1], { prescriptionItemId: "b", notDispensedReason: "patient has it" });
  assert.deepEqual(quoteLines(rows), [{ chargeCode: "Ca", quantity: 10 }]);
});

test("an out-of-stock line blocks until skipped; nothing billed at all is not dispensable", () => {
  const rows = rowsFrom([line("a", { inStock: false })]);
  assert.equal(rowState(rows[0]), "out-of-stock");
  assert.equal(canDispense(rows), false);
  rows[0].skip = true; rows[0].reason = "no stock";
  assert.equal(canDispense(rows), false); // no ready line: nothing to bill
});

test("a line already dispensed in full is left off the bill, cash payment is in major units, chips show expiry", () => {
  const rows = rowsFrom([line("a"), line("b", { remainingQty: 0 })]);
  assert.equal(rowState(rows[1]), "nothing-left");
  assert.ok(canDispense(rows));
  assert.equal(dispenseBody("w1", rows, 1120).payments[0].amount, 11.2);
  assert.equal(batchChip(rows[0].batches[0]), "B123 · exp 03/2027 ×10");
});
