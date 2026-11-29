// CLN-045 QA (independent of the engineer's tests): safety guards for quick-consult mode. Source and pure-rule checks only (no browser).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { doneBlockers, hasPhrase, MODE_KEY, readMode, saveMode, togglePhrase } from "../../app/components/consult/quick/quickModel.ts";
import { closeView } from "../../app/components/consult/closeout/closeLogic.ts";

const consultDir = fileURLToPath(new URL("../../app/components/consult/", import.meta.url));
const read = (rel) => readFileSync(join(consultDir, rel), "utf8");
const walk = (d) => readdirSync(d).flatMap((f) => (statSync(join(d, f)).isDirectory() ? walk(join(d, f)) : [join(d, f)]));
const strip = (s) => s.replace(/\/\*[^]*?\*\//g, "").replace(/^\s*\/\/.*$/gm, "");

const NOTE = { subjective: "s", objective: "", assessment: "", plan: "", diagnosis: "J06.9" };
const drug = { drugName: "Amoxicillin" };

test("QA safety: the quick-consult files never call a prescription, sign or allergy endpoint themselves", () => {
  for (const f of ["quick/QuickConsult.tsx", "quick/quickModel.ts"]) {
    const src = strip(read(f));
    assert.doesNotMatch(src, /\/sign\b|prescriptions|apply-set|repeat-last|authedFetch|api\.(post|put|patch|delete)/, f);
  }
  // the only network read in the quick layout is the doctor's own note templates
  assert.deepEqual(strip(read("quick/QuickConsult.tsx")).match(/["'`]\/[a-z][\w/-]*["'`]/g), ['"/clinical/note-templates"']);
});

test("QA safety: a prescription is signed from exactly one place (useRxSigning), which only RxPanel drives", () => {
  const signers = walk(consultDir).filter((f) => /\.tsx?$/.test(f)).filter((f) => /prescriptions\/\$\{[^}]+\}\/sign`/.test(strip(readFileSync(f, "utf8"))));
  assert.deepEqual(signers.map((f) => f.slice(consultDir.length)), ["rx/useRxSigning.ts"]);
  const users = walk(consultDir).filter((f) => /\.tsx?$/.test(f)).filter((f) => /confirmSignRx|reviewAndSign\b(?!["'])/.test(strip(readFileSync(f, "utf8")).replace(/"reviewAndSign"/g, "")));
  assert.deepEqual(users.map((f) => f.slice(consultDir.length)).sort(), ["rx/RxPanel.tsx", "rx/useRxSigning.ts"]);
  // the close-out hook signs the NOTE only
  assert.doesNotMatch(strip(read("closeout/useCloseOut.ts")), /prescriptions/);
});

test("QA safety: Done in quick mode stays blocked for every way an Rx can be unsigned, and opens once diagnosis + signed Rx exist", () => {
  const blocked = (a) => doneBlockers(closeView({ note: NOTE, noteStatus: "draft", entryStatus: "in_consult", rxItems: [], rxStatus: "draft", ...a }).issues);
  assert.deepEqual(blocked({ rxItems: [drug], rxStatus: "draft" }), ["rxUnsigned"]);
  assert.deepEqual(blocked({ rxItems: [drug], rxStatus: "signed" }), []);
  assert.deepEqual(blocked({ rxItems: [{ drugName: "  " }], rxStatus: "draft" }), []); // a blank pad row is no prescription
  assert.deepEqual(blocked({ note: { ...NOTE, diagnosis: "  " }, rxItems: [drug], rxStatus: "signed" }), ["noDiagnosis"]);
  assert.deepEqual(blocked({ note: { ...NOTE, diagnosis: "" }, rxItems: [drug] }), ["noDiagnosis", "rxUnsigned"]);
});

test("QA: every close-out issue other than an empty note blocks Done in quick mode (a new issue id must be decided here)", () => {
  const ids = [...read("closeout/closeLogic.ts").match(/export type CloseIssue = ([^;]+);/)[1].matchAll(/"(\w+)"/g)].map((m) => m[1]);
  assert.deepEqual(ids.sort(), ["noDiagnosis", "noteEmpty", "rxUnsigned"]);
  assert.deepEqual(doneBlockers(ids), ["noDiagnosis", "rxUnsigned"].sort((a, b) => ids.indexOf(a) - ids.indexOf(b)));
});

test("QA privacy: the only thing stored in the browser is the layout flag", () => {
  const w = new Map();
  const store = { getItem: (k) => w.get(k) ?? null, setItem: (k, v) => void w.set(k, v) };
  for (const m of ["auto", "quick", "full"]) saveMode(store, m);
  assert.deepEqual([...w.keys()], [MODE_KEY]);
  assert.match(MODE_KEY, /^nabd\.consult\.mode$/); // no patient, visit or staff id in the key
  assert.ok(["auto", "quick", "full"].includes(w.get(MODE_KEY)));
  w.set(MODE_KEY, "patient-123 J06.9");
  assert.equal(readMode(store), "auto"); // anything but a known flag is ignored, never echoed
  const touching = walk(consultDir).filter((f) => /\.tsx?$/.test(f)).filter((f) => /localStorage|sessionStorage/.test(strip(readFileSync(f, "utf8"))));
  for (const f of touching.filter((f) => /\/quick\/|VisitWorkspace/.test(f))) {
    const lines = strip(readFileSync(f, "utf8")).split("\n").filter((l) => /localStorage|sessionStorage/.test(l));
    for (const l of lines) assert.match(l, /readMode\(|saveMode\(/, `${f}: ${l.trim()}`);
  }
});

test("QA: switching layout only changes the layout flag (no note, Rx or diagnosis reset)", () => {
  const ws = strip(read("visit/VisitWorkspace.tsx"));
  const setMode = ws.match(/const setMode = [^\n]+/)[0];
  assert.doesNotMatch(setMode, /note|pad|Rx|reset|diagnos/i);
  const onFull = ws.match(/onFull=\{[^\n]+\}/)[0];
  assert.doesNotMatch(onFull, /note|pad\.|reset|diagnos|setNote/i);
  assert.equal((ws.match(/<RxPanel /g) ?? []).length, 1);
  assert.equal((ws.match(/useNoteEditor\(/g) ?? []).length, 1); // one note state for both layouts
  assert.equal((ws.match(/useRxPad\(/g) ?? []).length, 1);
});

test("QA: the safety strip, banners and Rx conflict dialog stay mounted in quick mode (not inside the full-only branches)", () => {
  const ws = strip(read("visit/VisitWorkspace.tsx"));
  for (const needle of ["<SafetyStrip", "<NoteBanners", "<RxConflictDialog", "<ConflictDialog"]) {
    const at = ws.indexOf(needle);
    assert.ok(at > 0, needle);
    const line = ws.slice(ws.lastIndexOf("\n", at), at);
    assert.doesNotMatch(line, /full\s*&&|quick\s*\?|!quick/, needle);
  }
});

test("QA: quick-mode UI is token/logical-CSS only and keeps 44 px targets (no new CSS file, chips use chipTouch)", () => {
  const ui = strip(read("quick/QuickConsult.tsx"));
  assert.doesNotMatch(ui, /style=\{\{|#[0-9a-fA-F]{3,6}\b|\d+px/);
  assert.match(ui, /chipTouch/);
  assert.match(strip(read("diagnosis/DiagnosisCombobox.tsx")), /quick-diagnosis-chips[^]*chipTouch/);
  assert.match(ui, /aria-pressed=\{on\}/);
  assert.match(ui, /htmlFor="subjective"/);
});

// Was defect D1 (fixed): a chip whose text is only a substring of typed text must not show as on or delete typed text.
test("QA defect CLN-045-D1: tapping a chip never edits text the chip did not add", () => {
  const typed = "Fever for 3 days, no rash";
  assert.equal(hasPhrase(typed, "Fever"), false);
  const on = togglePhrase(typed, "Fever");
  assert.equal(on, typed + "\n\nFever");
  assert.equal(togglePhrase(on, "Fever"), typed);
});
