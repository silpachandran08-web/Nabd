// CLN-015 the doctor's results inbox: ordering, the critical countdown, the acknowledge rules, the R key and the wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/resultsInbox.ts");
const { resourcesFor } = await import("../../../../packages/api-client/sse/patch.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8")).results;
const row = (o = {}) => ({ id: "a", patientId: "p", patient: "Asha", sourceKind: "lab", test: "Potassium", value: "6.1 mmol/L", flag: "critical", status: "new", releasedAt: "2026-12-01T10:00:00Z", ackDueAt: "2026-12-01T10:15:00Z", addToNextVisit: false, ...o });

test("AC2: a critical result still to acknowledge sorts first, oldest (most urgent) first; the rest newest first", () => {
  const out = m.sortItems([
    row({ id: "n1", flag: "normal", releasedAt: "2026-12-01T09:00:00Z" }),
    row({ id: "c2", releasedAt: "2026-12-01T10:05:00Z" }),
    row({ id: "n2", flag: "abnormal", releasedAt: "2026-12-01T11:00:00Z" }),
    row({ id: "c1", releasedAt: "2026-12-01T10:00:00Z" }),
    row({ id: "done", status: "critical_acknowledged", releasedAt: "2026-12-01T12:00:00Z" }),
  ]);
  assert.deepEqual(out.map((r) => r.id), ["c1", "c2", "done", "n2", "n1"]);
});

test("AC2: the countdown runs to the lab's deadline and then says overdue; no deadline, no clock", () => {
  const due = "2026-12-01T10:15:00Z";
  const at = (min, sec = 0) => Date.parse("2026-12-01T10:00:00Z") + (min * 60 + sec) * 1000;
  assert.deepEqual(m.countdown(due, at(0)), { text: "15:00", overdue: false });
  assert.deepEqual(m.countdown(due, at(14, 59)), { text: "00:01", overdue: false });
  assert.deepEqual(m.countdown(due, at(15)), { text: "00:00", overdue: false });
  assert.deepEqual(m.countdown(due, at(15, 1)), { text: "00:01", overdue: true });
  assert.equal(m.countdown(null, at(0)), null);
  assert.equal(m.countdown("garbage", at(0)), null);
});

test("AC2: a critical value is closed only with a read-back; anything else is just reviewed", () => {
  const crit = row();
  assert.equal(m.needsReadBack(crit), true);
  assert.equal(m.needsReadBack(row({ status: "critical_acknowledged" })), false);
  assert.equal(m.needsReadBack(row({ flag: "abnormal" })), false);
  assert.equal(m.ackProblem(crit, "  "), "readBackMissing");
  assert.equal(m.ackProblem(crit, "K 6.1 read back"), null);
  assert.equal(m.ackProblem(row({ flag: "normal" }), ""), null);
  assert.equal(m.ackProblem(row({ status: "reviewed" }), "x"), "alreadyDone");
  assert.deepEqual(m.ackBody(crit, " K 6.1 ", true), { outcome: "critical_acknowledged", readBack: "K 6.1", addToNextVisit: true });
  assert.deepEqual(m.ackBody(row({ flag: "normal" }), "ignored", false), { outcome: "reviewed", addToNextVisit: false });
});

test("the server's refusals have their own words", () => {
  assert.equal(m.refusalKey(409, "ALREADY_ACKNOWLEDGED"), "alreadyDone");
  assert.equal(m.refusalKey(409, "NO_CONSENT"), "noConsent");
  assert.equal(m.refusalKey(403, "not-licensed-clinician"), "notLicensed");
  assert.equal(m.refusalKey(403, "licence-expired"), "licenceExpired");
  assert.equal(m.refusalKey(403, "not-prescriber"), "notPrescriber");
  assert.equal(m.refusalKey(500, null), null);
});

test("keyboard R reviews, but never while typing and never with a modifier", () => {
  assert.equal(m.isReviewKey({ key: "r", target: { tagName: "BUTTON" } }), true);
  assert.equal(m.isReviewKey({ key: "R", target: { tagName: "LI" } }), true);
  assert.equal(m.isReviewKey({ key: "r", target: { tagName: "TEXTAREA" } }), false);
  assert.equal(m.isReviewKey({ key: "r", target: { tagName: "INPUT" } }), false);
  assert.equal(m.isReviewKey({ key: "r", target: { isContentEditable: true } }), false);
  assert.equal(m.isReviewKey({ key: "r", ctrlKey: true, target: {} }), false);
  assert.equal(m.isReviewKey({ key: "x", target: {} }), false);
});

test("pages merge by id, so a refetch never shows a row twice", () => {
  const a = { items: [row({ id: "1", flag: "normal" }), row({ id: "2", flag: "normal", releasedAt: "2026-12-01T09:00:00Z" })], newCount: 2, criticalCount: 0 };
  const b = { items: [row({ id: "2", flag: "normal", status: "reviewed", releasedAt: "2026-12-01T09:00:00Z" }), row({ id: "3", flag: "normal", releasedAt: "2026-12-01T08:00:00Z" })], newCount: 2, criticalCount: 0 };
  const merged = m.mergePages([a, b]);
  assert.deepEqual(merged.map((r) => r.id), ["1", "2", "3"]);
  assert.equal(merged[1].status, "reviewed");
});

test("the patient message: text is required and trimmed, the language is optional", () => {
  assert.equal(m.messageProblem("   "), "textMissing");
  assert.equal(m.messageProblem("x".repeat(1001)), "textTooLong");
  assert.equal(m.messageProblem("ok"), null);
  assert.deepEqual(m.messageBody(" hi ", null), { text: "hi" });
  assert.deepEqual(m.messageBody("hi", "ta"), { text: "hi", lang: "ta" });
});

test("AC1: a released or acknowledged result refreshes the inbox; the topic is subscribed with clinical:view", () => {
  assert.deepEqual(resourcesFor("lab.result.validated.v1"), ["results-inbox"]);
  assert.deepEqual(resourcesFor("clinical.result.acknowledged.v1"), ["results-inbox"]);
  assert.deepEqual(resourcesFor("lab.critical_value.raised.v1"), [], "the lab's own banner is unchanged");
  assert.match(src("lib/live.tsx"), /perms\.includes\("clinical:view"\)\) t\.push\("results"\)/);
});

test("the screen: states, no raw fetch, restricted controls absent, live refresh, keyboard, My Day badge", () => {
  const s = src("components/results/ResultsInbox.tsx");
  assert.doesNotMatch(s, /\bfetch\(|authedFetch/);
  assert.match(s, /canAct && selected\.status === "new"/, "acknowledge needs clinical:edit and is absent otherwise");
  assert.match(s, /canAct && messaging/);
  assert.match(s, /useLiveRefresh\(\["results-inbox"\]/);
  assert.match(s, /isReviewKey/);
  assert.match(s, /Skeleton/);
  assert.match(s, /ErrorState/);
  assert.match(s, /EmptyState/);
  assert.match(src("(clinic)/results/page.tsx"), /ResultsHome/);
  assert.match(src("(clinic)/results/ResultsHome.tsx"), /can\("lab:view"\)/, "the PHL-049 lab report list stays behind its own permission");
  assert.match(src("components/myday/MyDayParts.tsx"), /useResultsCounts/);
  const css = src("components/results/results.module.css");
  assert.doesNotMatch(css, /(margin|padding|border)-(left|right)|\b(left|right):|text-align: (left|right)/, "logical properties only");
});

test("every string the screen uses exists in en and hi", () => {
  const used = new Set();
  for (const f of ["components/results/ResultsInbox.tsx", "(clinic)/results/ResultsHome.tsx", "components/myday/MyDayParts.tsx"]) {
    for (const x of src(f).matchAll(/\bt\(\s*["`]([a-zA-Z.]+)(\$\{[^}]*\})?/g)) if (!x[2]) used.add(x[1]);
  }
  const get = (o, p) => p.split(".").reduce((a, k) => (a == null ? a : a[k]), o);
  for (const l of ["en", "hi"]) for (const k of used) assert.equal(typeof get(msgs(l), k), "string", `${l}: results.${k}`);
  const flat = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? flat(v, `${p}${k}.`) : [`${p}${k}`]));
  assert.deepEqual(flat(msgs("hi")).sort(), flat(msgs("en")).sort(), "hi has exactly the keys en has");
  for (const dyn of ["flag.normal", "flag.abnormal", "flag.critical", "filter.new", "filter.critical", "filter.all", "empty.new", "empty.critical", "empty.all",
    "status.new", "status.reviewed", "status.critical_acknowledged", "problem.readBackMissing", "problem.alreadyDone", "problem.textMissing", "problem.textTooLong",
    "refusal.alreadyDone", "refusal.notLicensed", "refusal.licenceExpired", "refusal.notPrescriber", "refusal.noConsent"]) {
    assert.equal(typeof get(msgs("en"), dyn), "string", dyn);
  }
});
