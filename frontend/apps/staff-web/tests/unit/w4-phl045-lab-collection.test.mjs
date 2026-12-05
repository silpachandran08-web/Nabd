// PHL-045 collection screen rules: fasting hours, the non-fasting warning, the request body, and the wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labCollection.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const en = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/shell.json", import.meta.url), "utf8")).lab;

const plan = (need) => ({
  orderId: "o1", patientId: "p1", patientName: "A B", mrn: "M1", fastingRequiredHours: need,
  containers: [
    { container: "sst_gold", drawSequence: 2, items: [{ itemId: "i1", code: "CHOL", name: "Cholesterol" }, { itemId: "i2", code: "TG", name: "Triglycerides" }] },
    { container: "edta_lavender", drawSequence: 4, items: [{ itemId: "i3", code: "CBC", name: "CBC" }] },
  ],
});

test("fasting hours: required when the order needs fasting, whole 0 to 24 otherwise", () => {
  assert.equal(m.hoursError(plan(8), ""), "missing");
  assert.equal(m.hoursError(plan(null), ""), null, "no requirement: blank is fine");
  assert.equal(m.hoursError(plan(8), "0"), null, "0 hours is an answer");
  assert.equal(m.hoursError(plan(8), "25"), "range");
  assert.equal(m.hoursError(plan(8), "-1"), "range");
  assert.equal(m.hoursError(plan(8), "4.5"), "range");
});

test("AC4: fewer hours than required warns; enough, or no requirement, does not", () => {
  assert.equal(m.belowFasting(plan(8), "4"), true);
  assert.equal(m.belowFasting(plan(8), "0"), true);
  assert.equal(m.belowFasting(plan(8), "8"), false);
  assert.equal(m.belowFasting(plan(8), ""), false, "blank is the 'missing' error, not the warning");
  assert.equal(m.belowFasting(plan(null), "0"), false);
});

test("AC1/AC2: the body sends one container per planned tube, in the server's order, with every item it serves", () => {
  const b = m.collectBody(plan(8), "name_phone", " 10 ", new Date("2026-12-04T08:00:00Z"));
  assert.deepEqual(b.identityCheck, { method: "name_phone" });
  assert.equal(b.fastingHours, 10);
  assert.deepEqual(b.containers, [{ container: "sst_gold", testItemIds: ["i1", "i2"] }, { container: "edta_lavender", testItemIds: ["i3"] }]);
  assert.equal(b.collectedAt, "2026-12-04T08:00:00.000Z");
  assert.equal(m.collectBody(plan(null), "name_dob", "", new Date()).fastingHours, undefined);
});

test("409 is recognised", () => {
  assert.equal(m.isConflict({ status: 409 }), true);
  assert.equal(m.isConflict(new Error("x")), false);
});

test("wiring: the screen uses the plan and label endpoints, every message key exists, the worklist links to it behind lab:collect", () => {
  const c = src("components/lab/LabCollection.tsx");
  assert.match(c, /collection-plan/);
  assert.match(c, /\/label/);
  assert.match(c, /idempotencyKey/);
  for (const k of [...c.matchAll(/\bt\("([\w.]+)"/g)].map((x) => x[1]).concat([...c.matchAll(/t\(`(\w+)\.\$\{/g)].map((x) => x[1]))) {
    assert.ok(k.split(".").reduce((o, p) => o?.[p], en.collection) !== undefined, `shell.lab.collection.${k}`);
  }
  for (const k of ["method.name_dob", "method.name_phone", "method.name_mrn", "hoursError.missing", "hoursError.range"]) {
    assert.ok(k.split(".").reduce((o, p) => o?.[p], en.collection) !== undefined, k);
  }
  const w = src("(clinic)/lab/worklist/page.tsx");
  assert.match(w, /lab:collect/);
  assert.match(w, /\/lab\/collect\?orderId=/);
  assert.doesNotMatch(w, /fetch\(/, "the worklist goes through the api client");
});
