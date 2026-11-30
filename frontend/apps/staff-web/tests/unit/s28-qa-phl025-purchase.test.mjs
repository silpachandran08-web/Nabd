// Sprint 28 QA of PHL-025 purchase screen. `node --test tests/unit/s28-qa-phl025-purchase.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const p = await import("../../app/lib/purchase.ts");
const screen = readFileSync(new URL("../../app/components/setup/PurchaseScreen.tsx", import.meta.url), "utf8");

test("blank, negative and fractional quantities are refused; a 0 suggestion is only ordered when edited", () => {
  for (const bad of ["", " ", "-1", "2.5", "abc"]) assert.ok(p.qtyProblem(bad), `"${bad}"`);
  const g = [{ supplierId: "s1", lines: [{ itemId: "a", suggestedQty: 0 }, { itemId: "b", suggestedQty: 4 }] }];
  assert.deepEqual(p.orderLines(g, {}).map((l) => l.itemId), ["b"], "a zero suggestion is not ordered");
  assert.deepEqual(p.orderLines(g, { a: "3" }).map((l) => [l.itemId, l.qty]), [["a", 3], ["b", 4]], "the user may order an item suggested at 0");
});

test("supplier form refuses terms and lead time out of the API range", () => {
  const ok = { ...p.EMPTY_SUPPLIER, name: "QA Meds" };
  assert.equal(p.supplierProblem(ok), null);
  for (const bad of [{ paymentTermsDays: "-1" }, { paymentTermsDays: "366" }, { leadTimeDays: "-1" }, { leadTimeDays: "91" }]) {
    assert.ok(p.supplierProblem({ ...ok, ...bad }), JSON.stringify(bad));
  }
});

test("the purchase page is behind pharmacy:purchase", () => {
  const page = readFileSync(new URL("../../app/(clinic)/pharmacy/purchase/page.tsx", import.meta.url), "utf8");
  assert.match(page, /AccessGate permission="pharmacy:purchase"/);
});

test("Create POs retried after a lost response reuses its Idempotency-Key", { skip: "PHL-025-D5 open: PurchaseScreen sends a new crypto.randomUUID() key per click, so a retry after a timeout drafts the POs twice" }, () => {
  const call = screen.split("\n").find((l) => l.includes('"/pharmacy/purchase-orders"'));
  assert.ok(call);
  assert.doesNotMatch(call, /randomUUID/);
  assert.match(screen, /intentKeys/);
});
