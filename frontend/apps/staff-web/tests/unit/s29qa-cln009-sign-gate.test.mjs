// QA t1 CLN-009: the sign dock must never be the only safety control, and must say why while warnings are open.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { stepDuration, stepSlot } from "../../app/components/consult/quick/phoneModel.ts";

const rx = readFileSync(new URL("../../app/components/consult/rx/RxPanel.tsx", import.meta.url), "utf8");

test("sign dock is gated by the decide permission (absent, not disabled)", () => {
  assert.match(rx, /mayDecideRx/);
});

test("open warnings show the resolve-first text", () => {
  assert.match(rx, /resolveTheWarningFirst/);
});

test("the sign button is not disabled by a client-side warning count (server 409 is the gate; button stays tappable to open the override sheet)", () => {
  const m = rx.match(/<button[^>]*sign[^>]*disabled=\{([^}]*)\}/is);
  if (m) assert.doesNotMatch(m[1], /openWarnings/);
});

test("duration stepper never goes below 1 day", () => {
  assert.equal(stepDuration("1 day", -1), "1 day");
  assert.equal(stepDuration("", -1), "1 day");
});

test("dose stepper never leaves the picker range", () => {
  assert.equal(stepSlot("4", 1), "4");
  assert.equal(stepSlot("0", -1), "0");
});
