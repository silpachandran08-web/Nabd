// PHL-047 result entry grid: the preview flag, comment rule, save decisions and the wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labResults.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8")).lab.results;
const band = { sex: "any", ageMinDays: 0, low: 4, high: 11, criticalLow: 2, criticalHigh: 30 };
const row = (o = {}) => ({ orderItemId: "i1", testId: "t1", code: "WBC", name: "WBC", rangeVersion: 1, history: [], range: band, ...o });

test("AC1: the flag shows as the value is typed, beside the range", () => {
  assert.equal(m.preview(6.5, band), "N");
  assert.equal(m.preview(3, band), "L");
  assert.equal(m.preview(12, band), "H");
  assert.equal(m.preview(1.5, band), "C");
  assert.equal(m.preview(31, band), "C");
  assert.equal(m.preview(null, band), null);
  assert.equal(m.preview(5, null), null, "no range: no flag");
  assert.equal(m.rangeText(band), "4 - 11");
  assert.equal(m.rangeText({ ...band, low: null }), "< 11");
  assert.equal(m.rangeText({ ...band, high: null }), "> 4");
  assert.equal(m.parseValue("6,5"), 6.5);
  assert.equal(m.parseValue("abc"), null);
});

test("AC4: beyond the measurable range a comment is needed before the save is sent", () => {
  const r = row({ measurableHigh: 500 });
  assert.equal(m.check(r, { value: "620", comment: "" }), "commentRequired");
  assert.equal(m.check(r, { value: "620", comment: "  " }), "commentRequired");
  assert.equal(m.check(r, { value: "620", comment: ">500, diluted" }), "send");
  assert.deepEqual(m.entryOf(r, { value: "620", comment: ">500, diluted" }), { orderItemId: "i1", value: 620, comment: ">500, diluted" });
  assert.equal(m.check(r, { value: "400", comment: "" }), "send", "inside the range needs none");
  assert.equal(m.entryOf(r, { value: "400", comment: "old" }).comment, undefined, "a stale comment is not sent for an in-range value");
});

test("a row saves only when it changed, is a number, and is not calculated", () => {
  assert.equal(m.check(row(), { value: "", comment: "" }), "skip");
  assert.equal(m.check(row(), { value: "x", comment: "" }), "invalid");
  assert.equal(m.check(row({ calculation: "LDL_FRIEDEWALD" }), { value: "120", comment: "" }), "skip");
  const saved = row({ current: { id: "r1", value: 6.5, flag: "N", deltaFlag: false, calculated: false, status: "entered" } });
  assert.equal(m.check(saved, m.draftOf(saved)), "skip", "unchanged: no request on Tab");
  assert.equal(m.check(saved, { value: "7", comment: "" }), "send");
});

test("AC2: the delta shown is the change from the previous result", () => {
  assert.equal(m.deltaPct(2.1, 1.0), 110);
  assert.equal(m.deltaPct(1.4, 1.0), 40);
  assert.equal(m.deltaPct(1, 0), null);
  assert.equal(m.deltaPct(null, 1), null);
});

test("the screen is wired: result grant, route, calls, states and both languages", () => {
  const c = src("components/lab/LabResults.tsx");
  assert.match(c, /includes\("lab:result"\)/, "no grant: the no-access state, nothing to type into");
  assert.match(c, /\/lab\/samples\/\$\{sheet\.sampleId\}\/results/);
  for (const s of ["Skeleton", "ErrorState", "EmptyState"]) assert.match(c, new RegExp(s), `${s} state`);
  assert.match(src("(clinic)/lab/results/page.tsx"), /LabResults/);
  const en = msgs("en"), hi = msgs("hi");
  const keys = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? keys(v, `${p}${k}.`) : [`${p}${k}`]));
  assert.deepEqual(keys(hi).sort(), keys(en).sort(), "hi has every key en has");
  for (const k of c.matchAll(/\bt\(\s*"([\w.]+)"/g)) assert.ok(keys(en).includes(k[1]), `en has ${k[1]}`);
});
