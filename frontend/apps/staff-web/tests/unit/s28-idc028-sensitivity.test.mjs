// IDC-028: sensitivity labels on the consult screen. Pure rules plus source guards (no browser).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { knownLabels, markRequest, SENSITIVITY_CATEGORIES, toggleCategory } from "../../app/lib/sensitivity.ts";

const read = (rel) => readFileSync(new URL(rel, import.meta.url), "utf8");
const control = read("../../app/components/consult/note/SensitivityControl.tsx");
const workspace = read("../../app/components/consult/visit/VisitWorkspace.tsx");
const messages = JSON.parse(read("../../../../packages/i18n/messages/en/consult.json")).sensitivity;
const migration = read("../../../../../db/migrations/V3930__idc028_sensitivity_labels.sql");

test("the six categories match the database check constraint", () => {
  assert.equal(SENSITIVITY_CATEGORIES.length, 6);
  for (const c of SENSITIVITY_CATEGORIES) {
    assert.ok(migration.includes(`'${c}'`), c);
    assert.ok(messages.category[c], `label for ${c}`);
  }
});

test("stored labels: known codes in fixed order; junk and unknown codes dropped", () => {
  assert.deepEqual(knownLabels(["sexual_violence", "mental_health", "astrology"]), ["mental_health", "sexual_violence"]);
  assert.deepEqual(knownLabels(undefined), []);
  assert.deepEqual(knownLabels("mental_health"), []);
});

test("toggling a category adds it in order and removes it again", () => {
  let s = toggleCategory([], "genetic");
  s = toggleCategory(s, "hiv_sti");
  assert.deepEqual(s, ["hiv_sti", "genetic"]);
  assert.deepEqual(toggleCategory(s, "hiv_sti"), ["genetic"]);
});

test("the mark request needs a category and a 5-500 character reason, trimmed", () => {
  assert.deepEqual(markRequest([], "Patient asked"), { ok: false, error: "pickCategory" });
  assert.deepEqual(markRequest(["genetic"], " abc "), { ok: false, error: "reasonLength" });
  assert.deepEqual(markRequest(["genetic"], "x".repeat(501)), { ok: false, error: "reasonLength" });
  assert.deepEqual(markRequest(["genetic"], "  Patient asked "), { ok: true, body: { categories: ["genetic"], reason: "Patient asked" } });
  for (const k of ["pickCategory", "reasonLength", "notAuthor", "saveFailed", "loading", "loadFailed", "none", "chip", "mark"]) assert.ok(messages[k], k);
});

test("the Mark sensitive action is absent (not disabled) without clinical:edit; the chip shows a lock", () => {
  assert.match(control, /\{canMark && \(/);
  assert.doesNotMatch(control, /disabled=\{!canMark\}/);
  assert.match(workspace, /<SensitivityControl [^>]*canMark=\{can\("clinical:edit"\)\}/);
  assert.match(control, /icon="lock"/);
  assert.match(control, /api\.post<[^>]*>\(`\/clinical\/notes\/\$\{noteId\}\/sensitivity`/);
});

test("loading, empty and error states, and a refused mark shows the not-author message", () => {
  assert.match(control, /<Skeleton /);
  assert.match(control, /<ErrorState [^>]*onRetry/);
  assert.match(control, /t\("none"\)/);
  assert.match(control, /e\.status === 403 \? "notAuthor"/);
});

test("IDC-028 unmark: clearing every category is allowed only when the record already carries labels", () => {
  assert.deepEqual(markRequest([], "Patient asked", ["genetic"]), { ok: true, body: { categories: [], reason: "Patient asked" } });
  assert.deepEqual(markRequest([], "Patient asked", []), { ok: false, error: "pickCategory" });
  assert.deepEqual(markRequest([], "abc", ["genetic"]), { ok: false, error: "reasonLength" });
  // `labels` is load.labels narrowed to the ok state (load is not narrowed inside submit())
  assert.match(control, /const labels = load\.labels;[\s\S]*markRequest\(selected, reason, labels\)/);
  for (const k of ["unmarkHint", "notAuthorRecord"]) assert.ok(messages[k], k);
});

test("IDC-028 allergies: chip and Mark sensitive on each allergy row, the action absent without clinical:edit", () => {
  const section = read("../../app/(clinic)/patients/drawer/AllergySection.tsx");
  const allergy = read("../../app/(clinic)/patients/drawer/AllergySensitivity.tsx");
  assert.match(section, /<AllergySensitivity allergyId=\{a\.id\} labels=\{a\.sensitivity\} canMark=\{clinicalEdit\}/);
  assert.match(allergy, /\{canMark && \(/);
  assert.doesNotMatch(allergy, /disabled=\{!canMark\}/);
  assert.match(allergy, /api\.post\(`\/clinical\/allergies\/\$\{allergyId\}\/sensitivity`/);
  assert.match(allergy, /icon="lock"/);
  assert.match(allergy, /e\.status === 403 \? "notAuthorRecord"/);
});
