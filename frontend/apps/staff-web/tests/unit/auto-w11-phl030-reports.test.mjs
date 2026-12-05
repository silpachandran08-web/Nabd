// PHL-030 pharmacy report helpers. `node --test tests/unit/auto-w11-phl030-reports.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";

const r = await import("../../app/lib/pharmacyReports.ts");

test("attach rate is a one-decimal percentage, and a dash when nothing was signed", () => {
  assert.equal(r.ratePct(0.5), "50.0%");
  assert.equal(r.ratePct(0.3333), "33.3%");
  assert.equal(r.ratePct(null), "-");
});

test("csv quotes commas and quotes, and neutralises spreadsheet formulas but keeps negative numbers", () => {
  assert.equal(r.csvCell('a,"b"'), '"a,""b"""');
  assert.equal(r.csvCell("=SUM(A1)"), "'=SUM(A1)");
  assert.equal(r.csvCell(-5), "-5");
  assert.equal(r.csvCell(null), "");
  assert.equal(r.toCsv(["x", "y"], [[1, "a,b"]]), 'x,y\r\n1,"a,b"\r\n');
});

test("four report tabs in order", () => {
  assert.deepEqual(r.REPORT_TABS.map((t) => t.id), ["valuation", "sales", "attach", "movements"]);
});
