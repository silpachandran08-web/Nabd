// ADM-034 plan comparison model and PLT-057 support-access notice model; plus i18n parity (en/hi) for the keys they use.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { comparisonPlans, moduleRows, MODULE_ORDER } from "../../app/components/plan/planComparison.ts";
import { openRequests, scopeKey } from "../../app/(clinic)/account/supportAccessScope.ts";

const cat = [
  { code: "plus", name: "Clinic Plus", currency: "AED", priceMinor: 90000, pricingBasis: "per_doctor", modules: ["billing", "queue_eta", "custom_x"], limits: { seats: 15, branches: 3 } },
  { code: "basic", name: "Basic", currency: "AED", priceMinor: 30000, modules: ["billing"], limits: { seats: 3, branches: 1, visitsPerMonth: 200 } },
  { code: "inr", name: "India", currency: "INR", priceMinor: 100, modules: [] },
  { name: "no code", currency: "AED" },
];

test("plans: clinic currency only, cheapest first, codeless dropped, defaults safe", () => {
  const p = comparisonPlans(cat, "AED");
  assert.deepEqual(p.map((x) => x.code), ["basic", "plus"]);
  assert.equal(p[0].pricingBasis, "per_clinic");
  assert.equal(p[0].visitsPerMonth, 200);
  assert.equal(p[1].visitsPerMonth, null); // no limit
  assert.equal(comparisonPlans(cat, null).length, 3);
  assert.deepEqual(comparisonPlans(undefined, "AED"), []);
});

test("module rows follow the closed list, only modules some plan has, unknown codes last", () => {
  assert.deepEqual(moduleRows(comparisonPlans(cat, "AED")), ["queue_eta", "billing", "custom_x"]);
  assert.equal(MODULE_ORDER.length, 14);
});

test("support access: only waiting or open requests; unknown scope reads as the strictest", () => {
  const items = [{ id: "1", status: "requested" }, { id: "2", status: "active" }, { id: "3", status: "declined" }, { id: "4", status: "expired" }];
  assert.deepEqual(openRequests(items).map((r) => r.id), ["1", "2"]);
  assert.deepEqual(openRequests(undefined), []);
  assert.equal(scopeKey("redacted_patient_view"), "redacted_patient_view");
  assert.equal(scopeKey("anything"), "config_only");
});

const msgs = (l, f) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/${f}.json`, import.meta.url), "utf8"));
const keys = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (v && typeof v === "object" ? keys(v, `${p}${k}.`) : [`${p}${k}`]));

test("hi has every key en has for planCompare and supportTicket.access", () => {
  for (const [f, path] of [["billing", ["planCompare"]], ["common", ["supportTicket", "access"]]]) {
    const pick = (o) => path.reduce((a, k) => a[k], o);
    assert.deepEqual(keys(pick(msgs("hi", f))).sort(), keys(pick(msgs("en", f))).sort());
  }
});
