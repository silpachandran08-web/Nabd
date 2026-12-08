// ADM-033: the compliance health card's rules (order, tally, worst light, safe link) and its wiring (compliance:view only, own tab, overview tile).
// COM-058: the complaints queue's rules (levels, deadline state, which step is open, desk form) and its wiring (inbox:view reads, inbox:edit steps, loading/empty/error).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const h = await import("../../app/components/setup/complianceHealth.ts");
const c = await import("../../app/components/growth/complaints.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msg = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8"));
const L = (code, status) => ({ code, status, summary: "x", fixUrl: "/setup" });

test("the nine lights come in the card's order and an unknown code goes last", () => {
  const shuffled = [...h.CODES].reverse().map((k) => L(k, "green"));
  assert.deepEqual(h.sortLights([L("future", "green"), ...shuffled]).map((l) => l.code), [...h.CODES, "future"]);
  assert.equal(h.CODES.length, 9);
});

test("the tally counts each colour; the worst light is red, then amber, then unknown, then green", () => {
  const lights = [L("licences", "red"), L("dpa", "amber"), L("retention", "green"), L("breach_drill", "unknown"), L("tax_registration", "green")];
  assert.deepEqual(h.tally(lights), { red: 1, amber: 1, green: 2, unknown: 1 });
  assert.equal(h.worst(lights), "red");
  assert.equal(h.worst([L("a", "green"), L("b", "unknown")]), "unknown");
  assert.equal(h.worst([L("a", "green"), L("b", "amber"), L("c", "unknown")]), "amber");
  assert.equal(h.worst([L("a", "green")]), "green");
  assert.equal(h.worst([]), "unknown");
});

test("a fix link is followed only inside the app", () => {
  assert.equal(h.safeFix("/setup/licences"), "/setup/licences");
  for (const bad of ["https://evil.example/x", "//evil.example", "/\\evil", "javascript:alert(1)", "", null, undefined]) assert.equal(h.safeFix(bad), null, String(bad));
});

test("the card is a tab of Setup that exists only with compliance:view, and the overview tile replaces the old tile for that role", () => {
  const tabs = src("(clinic)/setup/setupTabs.ts");
  assert.match(tabs, /key: "compliance", label: "Compliance health"/);
  assert.match(src("(clinic)/setup/layout.tsx"), /\(t\.key !== "compliance" \|\| canCompliance\)/);
  assert.match(src("(clinic)/setup/compliance/page.tsx"), /AccessGate permission="compliance:view"/);
  const ov = src("(clinic)/overview/page.tsx");
  assert.match(ov, /\{can\("compliance:view"\) && <ComplianceHealthTile \/>\}/);
  assert.match(ov, /health !== null && !can\("compliance:view"\)/);
});

test("the card has loading, empty and error states, names every status in words and keeps the unknown light", () => {
  const p = src("components/setup/ComplianceHealthCard.tsx");
  assert.match(p, /<Skeleton/); assert.match(p, /<EmptyState/); assert.match(p, /<ErrorState/);
  assert.match(p, /StatusPill tone=\{TONE\[l\.status\]\} label=\{t\(`status\.\$\{l\.status\}`\)\}/);
  assert.match(p, /\/setup\/compliance-health/);
});

test("every string of the card and the queue exists in en and hi with the same keys", () => {
  const keys = (o, pre = "") => Object.entries(o).flatMap(([k, v]) => (v && typeof v === "object" ? keys(v, `${pre}${k}.`) : [`${pre}${k}`]));
  for (const ns of ["complianceHealth", "complaints"]) {
    assert.deepEqual(keys(msg("hi")[ns]).sort(), keys(msg("en")[ns]).sort(), ns);
  }
  for (const code of h.CODES) assert.ok(msg("en").complianceHealth.codes[code], code);
  for (const s of ["green", "amber", "red", "unknown"]) assert.ok(msg("hi").complianceHealth.status[s], s);
});

test("a complaint is open until resolved; only an unacknowledged open one can be acknowledged; escalation goes only upward to 2 or 3", () => {
  assert.deepEqual(["new", "in_progress", "escalated", "resolved", "closed"].map(c.isOpen), [true, true, true, false, false]);
  assert.equal(c.canAcknowledge({ status: "new", acknowledgedAt: null }), true);
  assert.equal(c.canAcknowledge({ status: "in_progress", acknowledgedAt: "2026-01-01T00:00:00Z" }), false);
  assert.equal(c.canAcknowledge({ status: "resolved", acknowledgedAt: null }), false);
  assert.deepEqual([1, 2, 3].map(c.nextLevels), [[2, 3], [3], []]);
  assert.equal(c.levelLabel(3), "L3");
});

test("the deadline state is late, due within 6 hours, on time or closed", () => {
  const now = new Date("2026-03-01T12:00:00Z");
  assert.equal(c.dueState({ status: "new", slaDueAt: "2026-03-01T11:59:00Z" }, now), "overdue");
  assert.equal(c.dueState({ status: "new", slaDueAt: "2026-03-01T17:00:00Z" }, now), "soon");
  assert.equal(c.dueState({ status: "escalated", slaDueAt: "2026-03-03T12:00:00Z" }, now), "ok");
  assert.equal(c.dueState({ status: "resolved", slaDueAt: "2026-02-01T12:00:00Z" }, now), "closed");
});

test("the desk form needs a category and a channel; the description is optional and capped; the request carries nothing else", () => {
  assert.equal(c.draftProblem(c.emptyDraft), "category");
  assert.equal(c.draftProblem({ category: "billing", channel: "", description: "" }), "channel");
  assert.equal(c.draftProblem({ category: "billing", channel: "whatsapp", description: "" }), "channel"); // chat complaints come from the Edge, never the desk form
  assert.equal(c.draftProblem({ category: "billing", channel: "phone", description: "x".repeat(2001) }), "description");
  assert.equal(c.draftProblem({ category: "privacy", channel: "desk", description: "" }), null);
  assert.deepEqual(c.toRequest({ category: "billing", channel: "phone", description: "  " }), { category: "billing", channel: "phone" });
  assert.deepEqual(c.toRequest({ category: "billing", channel: "phone", description: " late bill " }), { category: "billing", channel: "phone", description: "late bill" });
});

test("the queue query leaves an empty filter out", () => {
  assert.equal(c.queueQuery("", "", null), "");
  assert.equal(c.queueQuery("open", "2", null), "?status=open&level=2");
  assert.equal(c.queueQuery("", "", "abc"), "?cursor=abc");
});

test("Growth mounts the queue with inbox:view; the steps and the log button exist only with inbox:edit; the form and steps send an Idempotency-Key", () => {
  assert.match(src("(clinic)/growth/page.tsx"), /complaints = can\("inbox:view"\)/);
  assert.match(src("(clinic)/growth/page.tsx"), /\{complaints && <ComplaintsPanel \/>\}/);
  const p = src("components/growth/ComplaintsPanel.tsx");
  assert.match(p, /const canEdit = can\("inbox:edit"\)/);
  assert.match(p, /\{canEdit && !logging &&/);
  assert.match(p, /\{canEdit && isOpen\(c\.status\) && mode === null/);
  assert.match(p, /<Skeleton/); assert.match(p, /<EmptyState/); assert.match(p, /<ErrorState/);
  assert.match((p.match(/idempotencyKey/g) ?? []).join(), /idempotencyKey/);
  assert.match(p, /\/compliance/); // a privacy complaint links to the privacy queue
  assert.match(p, /\/complaints\/\$\{id\}\/\$\{path\}/);
});
