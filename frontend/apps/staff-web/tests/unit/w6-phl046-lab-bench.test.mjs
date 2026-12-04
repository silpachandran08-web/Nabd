// PHL-046 bench rules and wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labBench.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8")).lab.bench;

test("accessions are trimmed, upper-cased, split on any separator and de-duplicated", () => {
  assert.equal(m.normaliseAccession("  abc-20261124-001 "), "ABC-20261124-001");
  assert.deepEqual(m.parseAccessions("abc-1\n ABC-1, abc-2;  "), ["ABC-1", "ABC-2"]);
  assert.deepEqual(m.parseAccessions("   "), []);
});

test("reject needs a note only for 'other'; a blank note is not sent", () => {
  assert.equal(m.rejectBody("other", "  "), null);
  assert.deepEqual(m.rejectBody("other", " mixed up "), { reason: "other", note: "mixed up" });
  assert.deepEqual(m.rejectBody("haemolysed", ""), { reason: "haemolysed" });
});

test("only samples before processing can be rejected", () => {
  for (const s of ["collected", "in_transit", "received"]) assert.equal(m.canReject(s), true);
  for (const s of ["rejected", "processed", "stored", "disposed"]) assert.equal(m.canReject(s), false);
});

test("the worklist shows the bench; strings exist in en and hi for every reason and status", () => {
  assert.match(src("(clinic)/lab/worklist/page.tsx"), /<LabBench \/>/);
  const bench = src("components/lab/LabBench.tsx");
  assert.match(bench, /input\.current\?\.focus\(\)/, "focus on load");
  assert.match(bench, /can\.includes\("lab:result"\)/, "reject is for the result permission");
  for (const l of ["en", "hi"]) {
    const b = msgs(l);
    for (const r of m.REJECT_REASONS) assert.ok(b.reasons[r], `${l} reason ${r}`);
    for (const s of ["collected", "in_transit", "received", "rejected", "processed", "stored", "disposed"]) assert.ok(b.status[s], `${l} status ${s}`);
    for (const n of ["requested", "blocked", "template_missing", "none"]) assert.ok(b.notice[n], `${l} notice ${n}`);
  }
});
