// PLT-048 QA: source checks on the erasure review (no browser run): touch targets, logical CSS, no raw fetch, step-up and idempotency used.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const dir = new URL("../../app/(clinic)/compliance/", import.meta.url);
const read = (f) => readFileSync(new URL(f, dir), "utf8");

test("the erasure review uses the api client, a step-up token and an idempotency key, never fetch", () => {
  const src = read("ErasureReview.tsx");
  assert.doesNotMatch(src, /\bfetch\(/);
  assert.match(src, /requestStepUpToken/);
  assert.match(src, /idempotencyKey/);
  assert.match(src, /can\("compliance:approve"\)/);
});

test("every interactive control class has a 44px target and the sheet uses logical properties only", () => {
  const css = read("compliance.module.css");
  for (const cls of [".input", ".primary, .secondary", ".choice"]) {
    const line = css.split("\n").find((l) => l.startsWith(cls));
    assert.ok(line && /min-block-size: 44px/.test(line), `${cls} needs min-block-size: 44px`);
  }
  assert.doesNotMatch(css, /(margin|padding|border)-(left|right)\b|text-align: *(left|right)|\b(left|right): /);
});
