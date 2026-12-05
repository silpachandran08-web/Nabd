// CLN-056: gestational age label, today's-list badge, scan choice, next ANC visit and days overdue.
import { test } from "node:test";
import assert from "node:assert/strict";
const { gaLabel, badgeLabel, scanChosen, nextAnc, daysOverdue } = await import("../../app/lib/pregnancy.ts");

test("gestational age shows weeks and days; unknown or negative shows nothing", () => {
  assert.equal(gaLabel(0), "0w 0d");
  assert.equal(gaLabel(73), "10w 3d");
  assert.equal(gaLabel(280), "40w 0d");
  assert.equal(gaLabel(-1), "");
  assert.equal(gaLabel(null), "");
});

test("the badge carries the week", () => {
  assert.equal(badgeLabel(10), "ANC 10w");
  assert.equal(badgeLabel(undefined), "");
});

test("scan choice shows only when the scan EDD is the working one", () => {
  assert.equal(scanChosen({ eddSource: "scan", eddScan: "2026-10-18" }), true);
  assert.equal(scanChosen({ eddSource: "lmp", eddScan: "2026-10-18" }), false);
  assert.equal(scanChosen({ eddSource: "scan", eddScan: null }), false);
});

test("next ANC is the earliest due item, never a completed or past-window one", () => {
  const items = [
    { id: "1", code: "ANC1", dueFrom: "2026-01-01", dueTo: "2026-03-26", status: "completed" },
    { id: "2", code: "ANC3", dueFrom: "2026-07-16", dueTo: "2026-08-27", status: "due" },
    { id: "3", code: "ANC2", dueFrom: "2026-04-09", dueTo: "2026-07-02", status: "due" },
    { id: "4", code: "ANC0", dueFrom: "2025-01-01", dueTo: "2025-02-01", status: "past_window" },
  ];
  assert.equal(nextAnc(items).code, "ANC2");
  assert.equal(nextAnc([]), null);
});

test("days overdue counts from the window end, only for due items", () => {
  assert.equal(daysOverdue({ dueTo: "2026-07-02", status: "due" }, "2026-07-09"), 7);
  assert.equal(daysOverdue({ dueTo: "2026-07-02", status: "due" }, "2026-06-30"), 0);
  assert.equal(daysOverdue({ dueTo: "2026-07-02", status: "completed" }, "2026-07-09"), 0);
});
