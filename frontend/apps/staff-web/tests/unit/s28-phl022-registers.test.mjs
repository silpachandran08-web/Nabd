// PHL-022 register screen rules. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";

const r = await import("../../app/lib/registers.ts");

test("default range is the last 30 days to the clinic date; the query carries from and to", () => {
  assert.deepEqual(r.defaultRange("2026-11-29"), { from: "2026-10-30", to: "2026-11-29" });
  assert.equal(r.rangeQuery("2026-01-01", "2026-01-31", { cursor: "abc" }), "from=2026-01-01&to=2026-01-31&cursor=abc");
});

test("a correction needs a listed field, a value and a reason; quantity is a whole number", () => {
  const ok = { field: "patient_address", newValue: "12 Lake Road", reason: "Misheard" };
  assert.equal(r.draftProblem(ok), null);
  assert.ok(r.draftProblem({ ...ok, field: "item_id" }));
  assert.ok(r.draftProblem({ ...ok, newValue: " " }));
  assert.ok(r.draftProblem({ ...ok, reason: "" }));
  assert.ok(r.draftProblem({ field: "qty", newValue: "0", reason: "x" }));
  assert.equal(r.draftProblem({ field: "qty", newValue: "2", reason: "x" }), null);
});

test("only a correction row links back to its original", () => {
  assert.equal(r.linkText({ entryKind: "correction", correctsSeq: 12 }), "Corrects #12");
  assert.equal(r.linkText({ entryKind: "issue" }), null);
  assert.equal(r.REGISTER_TYPES[0].type, "IN_H1");
});
