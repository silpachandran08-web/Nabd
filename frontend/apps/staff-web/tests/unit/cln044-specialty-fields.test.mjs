// CLN-044: the schema-driven form model. The field sets are read from the seeding migration, so the rendering snapshot
// (descriptors per set) cannot drift from what the server serves.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { describe, toDraft, validate, toValues, step, serverErrors, formMode, sameDraft } = await import("../../app/lib/specialtyFields.ts");

const sql = readFileSync(new URL("../../../../../db/migrations/V4010__cln044_specialty_field_sets.sql", import.meta.url), "utf8");
const sets = {};
for (const m of sql.matchAll(/\('(\w+)', '(\w+)', '(visit|patient)',\s*'(\{.*?\})',\s*'(\{.*?\})'\)/g)) {
  sets[m[1]] = { id: m[1], profile: m[2], scope: m[3], version: 1, jsonSchema: JSON.parse(m[4]), uiHints: JSON.parse(m[5]) };
}

test("the migration seeds the five sourced field sets", () => {
  assert.deepEqual(Object.keys(sets).sort(), ["ayu_patient", "derm_patient", "derm_visit", "gyn_visit", "orth_visit"]);
});

const view = (id, locale = "en") => describe(sets[id], locale).map(({ key, label, widget, type, required, options, maxLength }) => ({ key, label, widget, type, required, options: options.map((o) => o.value + ":" + o.label), maxLength }));

test("rendering snapshot per field set", () => {
  assert.deepEqual(view("derm_visit"), [
    { key: "lesion_morphology", label: "Lesion morphology", widget: "textarea", type: "string", required: false, options: [], maxLength: 500 },
    { key: "distribution", label: "Distribution", widget: "textarea", type: "string", required: false, options: [], maxLength: 500 },
  ]);
  assert.deepEqual(view("derm_patient"), [{ key: "fitzpatrick", label: "Fitzpatrick skin type", widget: "chips", type: "string", required: false, options: ["I:I", "II:II", "III:III", "IV:IV", "V:V", "VI:VI"], maxLength: undefined }]);
  assert.deepEqual(view("orth_visit"), [{ key: "injury_side", label: "Side", widget: "chips", type: "string", required: false, options: ["left:Left", "right:Right"], maxLength: undefined }]);
  assert.deepEqual(view("gyn_visit"), [{ key: "lmp", label: "Last menstrual period", widget: "date", type: "string", required: false, options: [], maxLength: undefined }]);
  assert.deepEqual(view("ayu_patient"), [{ key: "prakriti", label: "Prakriti", widget: "text", type: "string", required: false, options: [], maxLength: 200 }]);
});

test("a label missing in the UI language falls back to English", () => {
  assert.equal(describe(sets.orth_visit, "hi")[0].label, "Side");
});

test("validation mirrors the server: enum, date, length; blanks are left out", () => {
  const orth = describe(sets.orth_visit, "en");
  assert.deepEqual(validate(orth, { injury_side: "middle" }), { injury_side: "invalid" });
  assert.deepEqual(validate(orth, { injury_side: "left" }), {});
  assert.deepEqual(toValues(orth, { injury_side: "" }), {});
  const gyn = describe(sets.gyn_visit, "en");
  assert.deepEqual(validate(gyn, { lmp: "2026-02-30" }), { lmp: "invalid" });
  assert.deepEqual(validate(gyn, { lmp: "2026-02-28" }), {});
  assert.deepEqual(validate(describe(sets.ayu_patient, "en"), { prakriti: "x".repeat(201) }), { prakriti: "tooLong" });
});

test("stepper, picker and number rules come from the schema", () => {
  const set = { jsonSchema: { type: "object", properties: { n: { type: "integer", minimum: 1, maximum: 3 }, c: { enum: ["a", "b", "c", "d", "e", "f", "g"] } }, required: ["n"] }, uiHints: {} };
  const [n, c] = describe(set, "en");
  assert.equal(n.widget, "stepper"); assert.equal(c.widget, "picker");
  assert.equal(step(n, "", 1), "1"); assert.equal(step(n, "1", 1), "2"); assert.equal(step(n, "3", 1), "3"); assert.equal(step(n, "1", -1), "1");
  assert.deepEqual(validate([n, c], { n: "", c: "" }), { n: "required" });
  assert.deepEqual(validate([n], { n: "4" }), { n: "tooBig" });
  assert.deepEqual(validate([n], { n: "1.5" }), { n: "invalid" });
  assert.deepEqual(toValues([n], { n: "2" }), { n: 2 });
});

test("server schema paths land on the field", () => {
  assert.deepEqual(serverErrors({ errors: [{ path: "/values/injury_side", message: "must be one of left, right" }] }), { injury_side: "must be one of left, right" });
  assert.deepEqual(serverErrors({ errors: [{ path: "/value", message: "bad" }] }, "fitzpatrick"), { fitzpatrick: "bad" });
  assert.deepEqual(serverErrors(null), {});
});

test("restricted controls are absent: no edit permission, lapsed plan or signed note without amend gives read-only", () => {
  const ok = { canView: true, canEdit: true, planWritable: true, signed: false, canAmend: true, hasFields: true };
  assert.equal(formMode(ok), "edit");
  assert.equal(formMode({ ...ok, canEdit: false }), "readonly");
  assert.equal(formMode({ ...ok, planWritable: false }), "readonly");
  assert.equal(formMode({ ...ok, signed: true }), "edit"); // amendment reason is asked for
  assert.equal(formMode({ ...ok, signed: true, canAmend: false }), "readonly");
  assert.equal(formMode({ ...ok, canView: false }), "hidden");
  assert.equal(formMode({ ...ok, hasFields: false }), "hidden");
});

test("draft round trip", () => {
  const f = describe(sets.derm_visit, "en");
  const d = toDraft(f, { distribution: "face" });
  assert.deepEqual(d, { lesion_morphology: "", distribution: "face" });
  assert.ok(sameDraft(d, { distribution: "face" }));
});
