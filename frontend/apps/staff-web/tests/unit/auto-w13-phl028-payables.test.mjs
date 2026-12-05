// PHL-028 payables helpers. `node --test tests/unit/auto-w13-phl028-payables.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";

const p = await import("../../app/lib/payables.ts");

test("amounts are positive with at most two decimals", () => {
  assert.equal(p.toMinor("6000"), 600000);
  assert.equal(p.toMinor("10.5"), 1050);
  assert.equal(p.toMinor("0"), null);
  assert.equal(p.toMinor("1.234"), null);
  assert.equal(p.toMinor("-5"), null);
  assert.equal(p.toMinor(""), null);
});

test("match label shows the signed difference only for a mismatch", () => {
  assert.equal(p.matchLabel("mismatch", 3.5), "Mismatch +3.5%");
  assert.equal(p.matchLabel("mismatch", "-10.00"), "Mismatch -10%");
  assert.equal(p.matchLabel("matched", 0.5), "Matched");
  assert.equal(p.matchLabel("pending"), "Invoice not entered");
});

test("a payment fills the oldest bills first and keeps the paisa exact", () => {
  const bills = [{ receiptId: "a", outstanding: 100.1 }, { receiptId: "b", outstanding: "50.20" }];
  assert.deepEqual(p.allocateOldestFirst("120.15", bills), { a: "100.10", b: "20.05" });
  assert.deepEqual(p.allocateOldestFirst("50", bills), { a: "50.00" });
  assert.deepEqual(p.allocateOldestFirst("500", bills), { a: "100.10", b: "50.20" });
});

test("a payment form is refused for a bad amount, an over-allocation or allocations above the payment", () => {
  const bills = [{ receiptId: "a", outstanding: 100 }];
  assert.match(p.paymentProblem("", {}, bills), /amount/);
  assert.match(p.paymentProblem("50", { a: "100.01" }, bills), /left to pay/);
  assert.match(p.paymentProblem("50", { a: "60" }, bills), /more than the payment/);
  assert.equal(p.paymentProblem("50", { a: "50" }, bills), null);
  assert.equal(p.paymentProblem("50", {}, bills), null); // paid on account
  assert.deepEqual(p.allocationBody({ a: "50", b: " " }), [{ receiptId: "a", amount: 50 }]);
});
