// S28 QA for CLN-011 (independent of cln011-smart-phrases.test.mjs): phrase expansion edges, hidden sections, restricted
// controls absent (not disabled), loading/empty/error states, and two open defects (skipped until fixed).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { phraseMap, expandPhrase, visibleSections, PHRASE_CODE } = await import("../../app/lib/smartPhrases.ts");

const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const m = phraseMap([{ code: ".fev", text: "Fever wording", scope: "clinic" }, { code: ".ab", text: "AB", scope: "personal" }]);

test("expansion: start of field, after a newline, never inside a word or for a wrong-case code", () => {
  assert.deepEqual(expandPhrase(".fev", 4, m), { text: "Fever wording ", caret: 14 });
  assert.equal(expandPhrase("line\n.fev", 9, m).text, "line\nFever wording ");
  assert.equal(expandPhrase("a.fev", 5, m), null);
  assert.equal(expandPhrase(".FEV", 4, m), null);
  assert.equal(expandPhrase(".fev more", 4, m).text, "Fever wording  more");
  assert.equal(expandPhrase(".fe", 3, m), null);
});

test("a personal phrase overrides a clinic phrase with the same code, whatever the list order", () => {
  const c = { code: ".fev", text: "CLINIC", scope: "clinic" }, p = { code: ".fev", text: "MINE", scope: "personal" };
  assert.equal(expandPhrase(".fev", 4, phraseMap([c, p])).text, "MINE ");
  assert.equal(expandPhrase(".fev", 4, phraseMap([p, c])).text, "MINE ");
});

test("the client code regex agrees with the server on the edge cases", () => {
  for (const ok of [".ab", ".a1", ".abcdefghijkl", ".12"]) assert.ok(PHRASE_CODE.test(ok), ok);
  for (const bad of [".FEV", ".f", ".abcdefghijklm", "fev", ".fév", ".١٢", ".fe_v", "..fe", ".fev.", ".fev\n"]) assert.ok(!PHRASE_CODE.test(bad), bad);
});

test("hidden sections: an empty or missing setting shows all four; whitespace-only text stays hidden", () => {
  assert.deepEqual([...visibleSections(undefined, {})].sort(), ["assessment", "objective", "plan", "subjective"]);
  assert.deepEqual([...visibleSections([], {})].length, 4);
  assert.deepEqual([...visibleSections(["plan"], { objective: "  " })], ["plan"]);
  assert.ok(visibleSections(["plan"], { objective: "BP 120/80" }).has("objective"));
});

test("restricted controls are absent, not disabled", () => {
  const tab = src("components/templates/TemplatesPhrasesTab.tsx");
  assert.match(tab, /const approver = can\("clinical:approve"\)/);
  assert.match(tab, /\{canEditScope\(t\.scope\) && \(/);
  assert.match(tab, /\{canEditScope\(x\.scope\) && \(/);
  assert.doesNotMatch(tab, /disabled=\{!(approver|editor|can)/);
  const tpl = src("components/consult/NoteTemplates.tsx");
  assert.match(tpl, /const approver = can\("clinical:approve"\)/);
  assert.match(tpl, /\(scope === "personal" \|\| approver\) &&/);
  assert.doesNotMatch(tpl, /disabled=\{!approver/);
  assert.match(src("components/workflows/OwnerWorkflows.tsx"), /<Can permission="setup:edit"><ClinicalDefaults \/><\/Can>/);
});

test("the templates & phrases tab has loading, empty and error states for both lists", () => {
  const tab = src("components/templates/TemplatesPhrasesTab.tsx");
  assert.equal((tab.match(/<Skeleton /g) ?? []).length, 2);
  assert.equal((tab.match(/<EmptyState /g) ?? []).length, 2);
  assert.equal((tab.match(/<ErrorState [^>]*onRetry/g) ?? []).length, 2);
});

test("the consult honours hidden noteSections in the note steps", () => {
  const steps = src("components/consult/note/NoteSteps.tsx");
  assert.match(steps, /visibleSections\(aids\.sections, note\)\.has\("assessment"\)/);
  assert.match(steps, /if \(!visibleSections\(aids\.sections, note\)\.has\("plan"\)\) return null;/);
});

// CLN-011-D2 (Medium): templates/ imports from consult/, the cross-feature edge FEF-012/013 removed (s12-fef013-domain test 290 fails).
// CLN-011-D2 fixed by the scrum master's fix agent
test("templates feature does not import from the consult feature", () => {
  assert.doesNotMatch(src("components/templates/TemplatesPhrasesTab.tsx"), /from "\.\.\/consult\//);
});

// CLN-011-D3 (Low): consult is an i18n-migrated folder (i18next/no-literal-string); CLN-011 replaced tx("templatesAreYourOwnOnly")
// with an English literal and added literal "Personal"/"Clinic" group labels.
// CLN-011-D3 fixed by the scrum master's fix agent
test("NoteTemplates.tsx has no new English JSX literals", () => {
  const tpl = src("components/consult/NoteTemplates.tsx");
  assert.doesNotMatch(tpl, />Personal templates are yours alone/);
  assert.doesNotMatch(tpl, /\["personal", "Personal"\]/);
  assert.match(tpl, /tx\("templatesAreYourOwnOnly"\)/);
});
