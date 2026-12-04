// CLN-009: one-handed phone consult. Pure checks of the stepper/tab rules plus wiring checks on the consult source.
// The timed targets (< 90 s favourite set + dose stepper + sign, < 30 s repeat last + sign) need a browser run: NOT MET here.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { stepSlot, stepSig, stepDuration, PHONE_TABS, PHONE_ROUTINE_TAPS, PHONE_REPEAT_TAPS } from "../../app/components/consult/quick/phoneModel.ts";

const src = (p) => readFileSync(new URL(`../../app/components/consult/${p}`, import.meta.url), "utf8");

test("dose stepper walks the picker's own steps and clamps at both ends; blank counts as 0", () => {
  assert.equal(stepSlot("1", 1), "1½");
  assert.equal(stepSlot("1", -1), "½");
  assert.equal(stepSlot("", 1), "½");
  assert.equal(stepSlot("0", -1), "0");
  assert.equal(stepSlot("4", 1), "4");
});

test("a stepper tap completes the pattern (blank siblings become 0) and only moves the tapped slot", () => {
  assert.deepEqual(stepSig({ sigPattern: "1-0-1" }, ["", "", ""], 1, 1), ["1", "½", "1"]);
  assert.deepEqual(stepSig({ sigPattern: null }, ["1", "", ""], 2, 1), ["1", "0", "½"]);
});

test("duration stepper is +-1 day, never below 1, and singular at 1", () => {
  assert.equal(stepDuration("5 days", 1), "6 days");
  assert.equal(stepDuration("5 days", -1), "4 days");
  assert.equal(stepDuration("1 day", -1), "1 day");
  assert.equal(stepDuration("2 weeks", 1), "15 days");
  assert.equal(stepDuration("", 1), "1 day");
});

test("the routine paths need no typing and few taps", () => {
  assert.deepEqual([...PHONE_TABS], ["note", "rx", "done"]);
  assert.ok(PHONE_ROUTINE_TAPS.length <= 10 && PHONE_REPEAT_TAPS.length <= 6);
});

test("sign button is never disabled by an open warning, and the sheet comes back on the next tap", () => {
  const panel = src("rx/RxPanel.tsx");
  assert.ok(!/disabled=\{rxSaving \|\| \(openWarnings/.test(panel));
  assert.match(panel, /data-testid="rx-sign-dock-btn"/);
  assert.match(src("rx/useRxSigning.ts"), /setDismissed\(new Set\(\)\)/);
  // the server, not this UI, refuses an unresolved severe allergy: signing only opens after the save shows nothing unresolved
  assert.match(src("rx/useRxSigning.ts"), /requiresDecision && !w\.resolved/);
});

test("autosave debounce stays 800 ms; phone tabs keep every panel mounted (hidden, not unmounted)", () => {
  assert.match(src("note/noteLogic.ts"), /LOCAL_DRAFT_MS\s*=\s*800/);
  const q = src("quick/QuickConsult.tsx");
  assert.match(q, /hidden=\{!show\("rx"\)\}/);
  assert.match(q, /role="tablist"/);
});

test("steppers are wired to the pad and thumb-sized on a phone", () => {
  assert.match(src("RxPad.tsx"), /stepDose\(i, 1\)/);
  assert.match(src("RxPad.tsx"), /stepDuration\(/);
  assert.match(src("RxPad.module.css"), /max-width: 430px\) \{ \.stepBtn \{ min-block-size: 44px/);
});
