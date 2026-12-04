// QA t1 FIN-030: the checkout chip against the real backend contract (unitPriceMinor is PER UNIT: net_minor / quantity).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { chipLine, visibleChips } = await import("../../app/lib/estimateChips.ts");

const perUnit = (qty, unitMinor) => ({ estimateItemId: "a", estimateNumber: "EST-0001", chargeCode: "CONS", description: "Consult", quantity: qty, unitPriceMinor: unitMinor, currency: "INR" });

test("quantity 1: the cart unit price equals the server unit price", () => {
  assert.equal(chipLine(perUnit(1, 40000), 0).unitPrice, 400);
});

test("quantity 2 at 400.00 each: the cart shows 400 per unit (server sends per-unit minor)", () => {
  assert.equal(chipLine(perUnit(2, 40000), 0).unitPrice, 400);
});

test("quantity 3 at 33.33 each stays exact", () => {
  assert.equal(chipLine(perUnit(3, 3333), 0).unitPrice, 33.33);
});

test("an item already on the bill is not offered twice", () => {
  assert.equal(visibleChips([perUnit(1, 100)], [{ estimateItemId: "a" }]).length, 0);
});

test("the checkout page fetches estimate chips only for a user who can bill", () => {
  const src = readFileSync(new URL("../../app/(clinic)/checkout/[queueEntryId]/page.tsx", import.meta.url), "utf8");
  assert.match(src, /if \(canBill\)/);
});
