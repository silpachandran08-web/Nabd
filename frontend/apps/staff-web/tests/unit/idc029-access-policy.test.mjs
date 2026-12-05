// IDC-029: Privacy & access screen. The model is pure; the wiring is checked on the source (screen only for setup:edit, step-up bound
// to "access-policy", loading/error states, simulator pickers, strings in en and hi).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { CATEGORIES, cellChoice, invalidPolicy, loosens, policyChanged, ruleFor, sameCells, setCell, setViewers } from "../../app/(clinic)/setup/access/accessPolicy.ts";

const page = readFileSync(new URL("../../app/(clinic)/setup/access/page.tsx", import.meta.url), "utf8");
const layout = readFileSync(new URL("../../app/(clinic)/setup/layout.tsx", import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/common.json`, import.meta.url), "utf8")).accessPolicy;
const leaves = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? leaves(v, `${p}${k}.`) : [`${p}${k}`]));

test("matrix cells: set, default removes, a department never overrides itself", () => {
  let c = setCell([], "a", "b", "deny");
  assert.equal(cellChoice(c, "a", "b"), "deny");
  assert.equal(cellChoice(c, "b", "a"), "default");
  c = setCell(c, "a", "b", "allow");
  assert.deepEqual(c, [{ viewerDepartmentId: "a", sourceDepartmentId: "b", effect: "allow" }]);
  assert.deepEqual(setCell(c, "a", "b", "default"), []);
  assert.equal(setCell(c, "a", "a", "deny"), c);
  assert.ok(sameCells(c, [{ ...c[0] }]));
  assert.ok(!sameCells(c, setCell(c, "a", "b", "deny")));
});

test("sensitive rows only tighten: care_team -> author_only, never back", () => {
  assert.ok(loosens("author_only", "care_team"));
  assert.ok(!loosens("care_team", "author_only"));
  let r = setViewers([], "genetic", "author_only");
  assert.equal(ruleFor(r, "genetic").viewers, "author_only");
  assert.equal(setViewers(r, "genetic", "care_team"), r, "a loosening is ignored");
  assert.equal(ruleFor([], "hiv_sti").viewers, "care_team", "platform default");
  assert.equal(CATEGORIES.length, 6);
});

test("policy checks match the server ranges", () => {
  const p = { visibilityMode: "CARE_TEAM_ONLY", doctorOwnPatientsDefault: true, breakGlassRoles: ["owner"], breakGlassMinutes: 30, exchangeApproverFallback: "owner", approvalSlaMinutes: 1440, policyVersion: 1 };
  assert.equal(invalidPolicy(p), null);
  assert.equal(invalidPolicy({ ...p, breakGlassMinutes: 4 }), "minutes");
  assert.equal(invalidPolicy({ ...p, approvalSlaMinutes: 14 }), "sla");
  assert.equal(invalidPolicy({ ...p, exchangeApproverFallback: " " }), "fallback");
  assert.ok(!policyChanged(p, { ...p }));
  assert.ok(policyChanged(p, { ...p, visibilityMode: "ALL_DEPARTMENTS" }));
});

test("screen: gated by setup:edit, step-up bound to access-policy, states, pickers", () => {
  assert.match(page, /<AccessGate permission="setup:edit"/);
  assert.match(layout, /can\("setup:edit"\) && <button.*\/setup\/access/, "entry point absent without setup:edit");
  assert.match(page, /requestStepUpToken\(code, STEP_UP_TARGET\)/);
  assert.match(page, /STEP_UP_TARGET = "access-policy"/);
  assert.match(page, /"If-Match"/);
  assert.match(page, /<Skeleton/);
  assert.match(page, /<ErrorState/);
  assert.match(page, /<EmptyState/);
  assert.match(page, /usePatientSearch/);
  assert.match(page, /"\/staff\?limit=50"/);
  assert.match(page, /\/settings\/privacy\/simulate/);
  assert.doesNotMatch(page, /placeholder="[^"]*(uuid|id)\b/i, "no raw id inputs");
});

test("strings: en and hi carry the same keys", () => {
  assert.deepEqual(leaves(msgs("hi")).sort(), leaves(msgs("en")).sort());
  assert.ok(leaves(msgs("en")).length > 50);
});
