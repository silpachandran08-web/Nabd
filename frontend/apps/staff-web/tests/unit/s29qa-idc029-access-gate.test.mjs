// S29 QA t3, IDC-029: /setup/access exists only for setup:edit, and the save carries the step-up and the version.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const page = readFileSync(new URL("../../app/(clinic)/setup/access/page.tsx", import.meta.url), "utf8");
const layout = readFileSync(new URL("../../app/(clinic)/setup/layout.tsx", import.meta.url), "utf8");

test("T3-029-14 entry point and page are gated on setup:edit", () => {
  assert.match(layout, /can\("setup:edit"\) && <button[^\n]*\/setup\/access/);
  assert.match(page, /<AccessGate permission="setup:edit"/);
});

test("T3-029-14b the save sends step-up and If-Match, and the simulator posts ids in the body, never in the URL", () => {
  assert.match(page, /"X-Step-Up-Token"/);
  assert.match(page, /"If-Match": String\(data\.policy\.policyVersion\)/);
  assert.doesNotMatch(page, /simulate\?/);
  assert.doesNotMatch(page, /simulate`?\s*\+/);
});

test("T3-029-14c the page keeps no policy or patient data in browser storage", () => {
  assert.doesNotMatch(page, /localStorage|sessionStorage/);
});
