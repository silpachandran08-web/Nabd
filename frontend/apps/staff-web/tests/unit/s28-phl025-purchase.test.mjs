// PHL-025 purchase screen rules. `node --test tests/unit/s28-phl025-purchase.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";

const p = await import("../../app/lib/purchase.ts");

const groups = [
  { supplierId: "s1", lines: [{ itemId: "a", suggestedQty: 15 }, { itemId: "b", suggestedQty: 11 }] },
  { supplierId: "s2", lines: [{ itemId: "c", suggestedQty: 20 }] },
  { supplierId: "s3", lines: [{ itemId: "d", suggestedQty: 5 }] },
  { supplierId: null, lines: [{ itemId: "e", suggestedQty: 9 }] },
];

test("three suppliers give lines for three suppliers; no-supplier items are not ordered", () => {
  const lines = p.orderLines(groups, {});
  assert.deepEqual([...new Set(lines.map((l) => l.supplierId))], ["s1", "s2", "s3"]);
  assert.equal(lines.find((l) => l.itemId === "e"), undefined);
  assert.deepEqual(lines[0], { supplierId: "s1", itemId: "a", qty: 15, suggestedQty: 15 });
});

test("an edited quantity wins; 0 drops the line and keeps the suggestion for the record", () => {
  const lines = p.orderLines(groups, { a: "20", b: "0" });
  assert.deepEqual(lines.filter((l) => l.supplierId === "s1"), [{ supplierId: "s1", itemId: "a", qty: 20, suggestedQty: 15 }]);
  assert.equal(p.qtyProblem("12"), null);
  assert.ok(p.qtyProblem("1.5"));
  assert.ok(p.qtyProblem("-2"));
});

test("a supplier needs a name, a 15-character GSTIN if given, terms 0-365 and lead time 0-90", () => {
  const ok = { ...p.EMPTY_SUPPLIER, name: "Alpha Meds", gstin: "29abcde1234f1z5" };
  assert.equal(p.supplierProblem(ok), null);
  assert.ok(p.supplierProblem({ ...ok, name: " " }));
  assert.ok(p.supplierProblem({ ...ok, gstin: "123" }));
  assert.ok(p.supplierProblem({ ...ok, paymentTermsDays: "400" }));
  assert.ok(p.supplierProblem({ ...ok, leadTimeDays: "x" }));
  assert.deepEqual(p.supplierBody(ok), { name: "Alpha Meds", gstin: "29ABCDE1234F1Z5", paymentTermsDays: 30, leadTimeDays: 2 });
});

test("tax ids read GSTIN and/or VAT, or a dash", () => {
  assert.equal(p.taxIds({ gstin: "29ABCDE1234F1Z5" }), "GSTIN 29ABCDE1234F1Z5");
  assert.equal(p.taxIds({ vatNo: "300012345600003" }), "VAT 300012345600003");
  assert.equal(p.taxIds({}), "—");
});
