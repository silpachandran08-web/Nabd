// PHL-038: offline payment methods (cash, UPI verify later, card off) and controlled classes never sellable from the offline copy.
import { test } from "node:test";
import assert from "node:assert/strict";
import { offlineBlock, offlinePaymentMethods, offlinePaymentOk } from "../../app/(clinic)/pharmacy/pos/posOffline.ts";

test("offline chooser: cash and UPI verify later on, card disabled", () => {
  const m = Object.fromEntries(offlinePaymentMethods().map((x) => [x.method, x]));
  assert.equal(m.cash.enabled, true); assert.equal(m.upi_unverified.enabled, true); assert.equal(m.card.enabled, false);
});
test("UPI verify later needs the customer's reference; card and unknown methods are refused", () => {
  assert.ok(offlinePaymentOk("cash", "")); assert.ok(offlinePaymentOk("upi_unverified", "UPI123"));
  assert.ok(!offlinePaymentOk("upi_unverified", "  ")); assert.ok(!offlinePaymentOk("card", "x")); assert.ok(!offlinePaymentOk("upi", "x"));
});
test("a controlled-register class cannot be added offline", () => {
  const copy = { rules: [{ class: "IN_NDPS", label: "NDPS", requiresRx: true, register: "IN_NDPS", ackRequired: true, pharmacistWarning: true }], prices: { i1: { effectiveFrom: "2020-01-01", effectiveTo: null } } };
  assert.equal(offlineBlock(copy, { id: "i1", class: "IN_NDPS", isRx: true }, "2026-12-06"), "rx");
});
