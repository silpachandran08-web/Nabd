// FEF-054: Doctor nav badges for Results and Recalls (source-level wiring; Record requests has no count endpoint yet).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const reg = await import("../../app/shell/navRegistry.ts");

test("doctor Results and Recalls carry badge sources; Records stays unbadged", () => {
  const doc = reg.NAV.doctor;
  assert.equal(doc.find((i) => i.id === "results").badge, "results");
  assert.equal(doc.find((i) => i.id === "recalls").badge, "recalls");
  assert.equal(doc.find((i) => i.id === "records").badge, undefined);
  assert.equal(reg.NAV.lab.find((i) => i.id === "lab-results").badge, undefined, "the lab bench item is not the doctor inbox");
});

test("badge queries go through the api client and only fire for permitted doctors", () => {
  const hook = src("shell/useNavBadges.ts");
  assert.match(hook, /labInboxQuery\(\), enabled: role === "doctor" && perms\.includes\("clinical:view"\)/);
  assert.match(hook, /role === "doctor" && q && \(perms\.includes\("queue:edit"\) \|\| !!me\)/);
  assert.match(hook, /results\.unread/);
  assert.match(hook, /recalls\.items\.length/);
  const q = src("lib/query.tsx");
  assert.match(q, /"\/lab\/reports\/inbox"/);
  assert.match(q, /\/recalls\/callbacks/);
  assert.doesNotMatch(hook + q, /\bfetch\(|authedFetch/);
});
