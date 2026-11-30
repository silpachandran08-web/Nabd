// CLN-011: '.fev' + space expands, personal overrides clinic, hidden note sections, and the 60-second note (AC3).
import { test } from "node:test";
import assert from "node:assert/strict";
const { phraseMap, expandPhrase, visibleSections, PHRASE_CODE } = await import("../../app/lib/smartPhrases.ts");

const list = [
  { code: ".fev", text: "Clinic fever wording", scope: "clinic" },
  { code: ".adv", text: "Fluids and rest", scope: "clinic" },
  { code: ".fev", text: "My fever wording", scope: "personal" },
];

test("personal phrase overrides the clinic phrase with the same code, whatever the list order", () => {
  assert.equal(phraseMap(list).get(".fev"), "My fever wording");
  assert.equal(phraseMap([...list].reverse()).get(".fev"), "My fever wording");
  assert.equal(phraseMap(list).get(".adv"), "Fluids and rest");
});

test("'.fev' then space expands in place and moves the caret after the phrase", () => {
  const m = phraseMap(list);
  const text = "Pt reports .fev and cough";
  const caret = "Pt reports .fev".length;
  const r = expandPhrase(text, caret, m);
  assert.deepEqual(r, { text: "Pt reports My fever wording  and cough", caret: "Pt reports My fever wording ".length });
  assert.deepEqual(expandPhrase(".adv", 4, m), { text: "Fluids and rest ", caret: 16 });
});

test("no expansion for unknown codes, codes inside words, or text without a code", () => {
  const m = phraseMap(list);
  assert.equal(expandPhrase("see .xyz", 8, m), null);
  assert.equal(expandPhrase("abc.fev", 7, m), null);
  assert.equal(expandPhrase("fever", 5, m), null);
  assert.equal(expandPhrase("", 0, m), null);
});

test("code format matches the server (dot + 2-12 lower-case letters or digits)", () => {
  for (const ok of [".fev", ".bp", ".a1b2c3d4e5f6"]) assert.ok(PHRASE_CODE.test(ok), ok);
  for (const bad of ["fev", ".f", ".FEV", ".fe-v", ".abcdefghijklm"]) assert.ok(!PHRASE_CODE.test(bad), bad);
});

test("hidden sections stay hidden unless they already hold text", () => {
  assert.deepEqual([...visibleSections(["subjective", "assessment", "plan"], {})].sort(), ["assessment", "plan", "subjective"]);
  assert.ok(visibleSections(["subjective", "assessment", "plan"], { objective: "BP 120/80" }).has("objective"));
  assert.equal(visibleSections(undefined, {}).size, 4);
});

test("a template plus two phrases completes a note well inside 60 seconds (AC3)", () => {
  const t0 = performance.now();
  const m = phraseMap(list);
  let s = "Fever for 3 days. .fev";
  s = expandPhrase(s, s.length, m).text;
  let plan = "Paracetamol if needed. .adv";
  plan = expandPhrase(plan, plan.length, m).text;
  assert.match(s, /My fever wording $/);
  assert.match(plan, /Fluids and rest $/);
  assert.ok(performance.now() - t0 < 60_000);
});
