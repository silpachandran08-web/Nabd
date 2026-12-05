// COM-055: the callback list's rules and the recall report's totals.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { telHref, outcomeBody, canLogOutcome, reportTotals, monthOf, OUTCOMES } = await import("../../app/components/growth/recallCallbacks.ts");
const src = (p) => readFileSync(new URL(`../../${p}`, import.meta.url), "utf8");

test("tel link keeps digits and a leading plus, and is absent without a usable number", () => {
  assert.equal(telHref("+91 98765-43210"), "tel:+919876543210");
  assert.equal(telHref(null), null);
  assert.equal(telHref("12"), null);
});

test("snooze is seven days; the other outcomes carry no day count", () => {
  assert.deepEqual(outcomeBody("snoozed"), { outcome: "snoozed", snoozeDays: 7 });
  assert.deepEqual(outcomeBody("no_answer"), { outcome: "no_answer" });
  assert.equal(OUTCOMES.length, 6);
});

test("only recall rows take an outcome", () => {
  assert.equal(canLogOutcome({ kind: "recall", recallId: "r1" }), true);
  assert.equal(canLogOutcome({ kind: "missed_follow_up", recallId: null }), false);
});

test("report totals add the rows and recompute conversion", () => {
  const t = reportTotals([{ key: "a", label: "A", due: 3, messaged: 2, booked: 1, conversionPct: 33.3, revenueMinor: 100 },
    { key: "b", label: "B", due: 1, messaged: 1, booked: 1, conversionPct: 100, revenueMinor: 50 }]);
  assert.deepEqual([t.due, t.messaged, t.booked, t.conversionPct, t.revenueMinor], [4, 3, 2, 50, 150]);
  assert.equal(reportTotals([]).conversionPct, 0);
  assert.equal(monthOf(new Date(2026, 11, 5)), "2026-12");
});

test("the controls are gated: outcome select needs queue:edit, the report needs reports:view via the page", () => {
  assert.match(src("app/components/growth/RecallCallbackList.tsx"), /canEdit && canLogOutcome/);
  assert.match(src("app/(clinic)/growth/page.tsx"), /results && <RecallResultsPanel/);
});
