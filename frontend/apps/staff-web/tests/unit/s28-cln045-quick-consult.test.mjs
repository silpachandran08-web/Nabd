// CLN-045: GP quick-consult mode. Pure rules plus source/migration guards (no browser). Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  doneBlockers, hasPhrase, isQuick, MAX_PHRASE_CHIPS, MODE_KEY, phraseChips, quickEnabled, readMode, ROUTINE_FOLLOW_UP_TAPS, saveMode, togglePhrase,
} from "../../app/components/consult/quick/quickModel.ts";

const read = (rel) => readFileSync(new URL(rel, import.meta.url), "utf8");
const migration = read("../../../../../db/migrations/V3860__cln045_gp_quick_consult.sql");
const workspace = read("../../app/components/consult/visit/VisitWorkspace.tsx");
const quickUi = read("../../app/components/consult/quick/QuickConsult.tsx");
const messages = JSON.parse(read("../../../../packages/i18n/messages/en/consult.json"));

const tpl = (i, subjective, extra = {}) => ({ id: `t${i}`, name: `Name ${i}`, subjective, favourite: false, ...extra });
const store = (init) => { const m = new Map(init ? [[MODE_KEY, init]] : []); return { getItem: (k) => m.get(k) ?? null, setItem: (k, v) => void m.set(k, v) }; };

test("AC4: quick mode is on only when the profile config says quickConsult true", () => {
  assert.equal(quickEnabled({ primary: "GP", config: { quickConsult: true } }), true);
  for (const bad of [null, undefined, { primary: null, config: { quickConsult: true } }, { primary: "DERM", config: {} }, { primary: "GP", config: null }, { primary: "GP", config: { quickConsult: "true" } }]) {
    assert.equal(quickEnabled(bad), false);
  }
});

test("AC2/AC4: the doctor's 'Full note' choice wins; a profile that does not allow quick mode is never quick", () => {
  assert.equal(isQuick("auto", true), true);
  assert.equal(isQuick("quick", true), true);
  assert.equal(isQuick("full", true), false);
  assert.equal(isQuick("quick", false), false);
});

test("the mode choice is remembered, and blocked storage falls back to auto without throwing", () => {
  const s = store();
  assert.equal(readMode(s), "auto");
  saveMode(s, "full");
  assert.equal(readMode(s), "full");
  assert.equal(readMode(store("junk")), "auto");
  const broken = { getItem() { throw new Error("blocked"); }, setItem() { throw new Error("blocked"); } };
  assert.equal(readMode(broken), "auto");
  assert.doesNotThrow(() => saveMode(broken, "quick"));
  assert.equal(readMode(undefined), "auto");
});

test("AC1: complaint chips come from templates with subjective text, capped", () => {
  const list = [tpl(1, "Cough, 3 days"), tpl(2, "   "), tpl(3, ""), tpl(4, " Fever ")];
  assert.deepEqual(phraseChips(list), [{ id: "t1", label: "Name 1", text: "Cough, 3 days" }, { id: "t4", label: "Name 4", text: "Fever" }]);
  assert.deepEqual(phraseChips(null), []);
  assert.equal(phraseChips(Array.from({ length: 30 }, (_, i) => tpl(i, "x"))).length, MAX_PHRASE_CHIPS);
});

test("AC1: tapping a chip appends to Subjective, keeps typed text, and tapping again removes only that text", () => {
  let s = "";
  s = togglePhrase(s, "Cough");
  assert.equal(s, "Cough");
  s = togglePhrase(s, "Fever");
  assert.equal(s, "Cough\n\nFever");
  assert.equal(hasPhrase(s, "Fever"), true);
  s = togglePhrase(`typed by doctor\n\nFever`, "Fever");
  assert.equal(s, "typed by doctor");
  assert.equal(togglePhrase("abc", "  "), "abc");
  assert.equal(togglePhrase("Cough  \n", "Fever"), "Cough\n\nFever");
});

test("AC1/AC3: Done stays blocked by a missing diagnosis or an unsigned prescription, not by an empty note", () => {
  assert.deepEqual(doneBlockers([]), []);
  assert.deepEqual(doneBlockers(["noDiagnosis", "noteEmpty", "rxUnsigned"]), ["noDiagnosis", "rxUnsigned"]);
  assert.deepEqual(doneBlockers(["noteEmpty"]), []);
});

test("AC1 (reasoned, not timed): the routine follow-up is 7 taps with no typing (well inside 60 seconds)", () => {
  assert.equal(ROUTINE_FOLLOW_UP_TAPS.length, 7);
  assert.equal(ROUTINE_FOLLOW_UP_TAPS.at(-1), "done");
});

test("AC4: migration turns quickConsult on for GP only, bumps the config version and is recorded", () => {
  assert.match(migration, /"quickConsult":true/);
  assert.match(migration, /config_version = config_version \+ 1/);
  assert.match(migration, /WHERE code = 'GP'/);
  assert.match(read("../../../../../db/migrations/VERSIONS"), /^V3860 CLN-045$/m);
});

test("AC2/AC3: quick mode reuses the full editor's Rx panel and note state; no second note model, no raw ids", () => {
  assert.match(workspace, /<QuickConsult[^]*rx=\{rxPanel\}/);
  assert.match(workspace, /const rxPanel = \([^]*<RxPanel /);
  assert.equal((workspace.match(/<RxPanel /g) ?? []).length, 1); // the one RxPanel (allergy checks + sign dialog) serves both layouts
  assert.match(workspace, /signedBlocked=\{quick \? blockers\.length > 0/);
  assert.match(quickUi, /can\("clinical:edit"\)/); // chips hidden without the permission
  assert.doesNotMatch(quickUi, />\s*\{[\w.?]*[iI]d\}\s*</); // no raw id rendered as text
});

test("every quick-consult string exists in the catalogue", () => {
  for (const k of ["title", "fullNote", "noReason", "complaints", "loadingChips", "chipsFailed", "retry", "noChips", "doneNeeds"]) assert.ok(messages.quickConsult[k], k);
  for (const k of ["noDiagnosis", "rxUnsigned", "noteEmpty"]) assert.ok(messages.quickConsult.blocker[k], k);
  for (const k of ["done", "quickMode", "loadingMode"]) assert.ok(messages.visitWorkspace[k], k);
});
