// Sprint 28 QA of ADM-051 (schedule & deliver drawer, public report-download page). `node --test tests/unit/s28-qa-adm051-schedule.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = (rel) => readFileSync(new URL(`../../${rel}`, import.meta.url), "utf8");
const i18n = (rel) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${rel}`, import.meta.url), "utf8"));
const drawer = src("app/(clinic)/reports/ScheduleDeliver.tsx");
const library = src("app/(clinic)/reports/ReportsLibrary.tsx");
const patientWeb = (rel) => readFileSync(new URL(`../../../patient-web/${rel}`, import.meta.url), "utf8");
const lib = i18n("en/shell.json").reportsLibrary;

test("the drawer is rendered only inside the reports:export block (absent, not disabled, otherwise)", () => {
  const at = library.indexOf("<ScheduleDeliver");
  assert.ok(at > 0, "drawer is mounted");
  const gate = library.lastIndexOf('can("reports:export")', at);
  assert.ok(gate > 0 && at - gate < 1200, "nearest preceding gate is reports:export");
  assert.doesNotMatch(drawer, /disabled=\{!?can\(/, "no permission-disabled controls");
});

test("save is idempotent across retries and the API errors map to messages, not a crash", () => {
  assert.match(drawer, /intentKeys\(\)/);
  assert.match(drawer, /idempotencyKey: keys\.current\.get\("schedule", body\)/);
  assert.match(drawer, /keys\.current\.done\("schedule"\)/, "a new schedule after success gets a fresh key");
  assert.match(drawer, /status === 422 \? "schedNotAllowed"/);
  assert.match(drawer, /status === 400 \? "schedInvalid"/);
});

test("list has loading, empty and error states; a failed delivery shows the owner's alert banner", () => {
  for (const s of ["<Skeleton", "<EmptyState", "<ErrorState"]) assert.ok(drawer.includes(s), s);
  assert.match(drawer, /failedDeliveries \?\? 0\) > 0/);
  assert.match(drawer, /role="alert">\{t\("schedFailedBanner"/);
});

test("every key the drawer uses exists in en shell.reportsLibrary (literal and templated)", () => {
  const keys = new Set([...drawer.matchAll(/\bt\("([A-Za-z0-9_]+)"/g)].map((m) => m[1]));
  for (const f of ["daily", "weekly", "monthly"]) keys.add(`schedFreq_${f}`);
  for (const s of ["sent", "pending", "failed"]) keys.add(`schedLast_${s}`);
  for (let d = 1; d <= 7; d++) keys.add(`schedDow_${d}`);
  const missing = [...keys].filter((k) => typeof lib[k] !== "string" || !lib[k].trim());
  assert.deepEqual(missing, []);
  assert.match(lib.schedFailedBanner, /\{reports\}/);
});

test("the report-download page accepts the 43-char base64url link id and the report keys exist in en", async () => {
  const { LINK_ID } = await import("../../../patient-web/app/lib/security.ts");
  assert.ok(LINK_ID.test("A".repeat(21) + "-_" + "z9".repeat(10)), "43-char OpaqueToken");
  for (const bad of ["short", "a/b".repeat(10), "x".repeat(129), "a b".repeat(10)]) assert.ok(!LINK_ID.test(bad), bad);
  const page = patientWeb("app/report-download/[token]/page.tsx");
  assert.match(page, /LINK_ID\.test\(token\) \? token : null/);
  assert.match(page, /kind="report"/);
  const en = i18n("en/patient.json");
  for (const k of ["reportTitle", "reportIntro", "reportDownload", "reportDone"]) assert.ok(en[k]?.trim(), k);
  assert.match(en.reportIntro, /\{date\}/);
  assert.match(en.reportIntro, /\{left\}/);
});

test("ADM-051 defect: hi/kn/te patient catalogues miss the report keys (raw key names shown; FEF-041 parity broken)",
  { skip: "ADM-051-D3 open: patient.json report* keys only in en; patient-catalogue.json not rebuilt" }, () => {
    for (const l of ["hi", "kn", "te"]) {
      const cat = i18n(`${l}/patient.json`);
      for (const k of ["reportTitle", "reportIntro", "reportDownload", "reportDone"]) assert.ok(cat[k]?.trim(), `${l}.${k}`);
    }
  });

test("ADM-051 defect: the drawer never sends filters (spec: a schedule = report, filters, ...)",
  { skip: "ADM-051-D4 open: ScheduleDeliver save body has no filters (period/threshold always defaults)" }, () => {
    const save = drawer.slice(drawer.indexOf("const body = {"), drawer.indexOf("setBusy(true)"));
    assert.match(save, /filters/);
  });
