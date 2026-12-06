// ADM-029: dual Gregorian + Umm al-Qura dates (same golden dates as the backend HijriDatesTest, 1446-1450 AH).
import { test } from "node:test";
import assert from "node:assert/strict";
import { formatDualDate, formatHijri } from "@nabd/i18n";

test("golden Hijri dates 1446-1450 AH", () => {
  assert.equal(formatHijri("2024-08-01"), "26 Muharram 1446 AH");
  assert.equal(formatHijri("2025-06-26"), "1 Muharram 1447 AH");
  assert.equal(formatHijri("2026-06-21"), "6 Muharram 1448 AH");
  assert.equal(formatHijri("2027-03-10"), "2 Shawwal 1448 AH");
  assert.match(formatHijri("2028-01-01"), /^4 Sha.+n 1449 AH$/);
  assert.match(formatHijri("2029-05-05"), /^21 Dhu.+ 1450 AH$/);
});

test("dual date shows both calendars only when Hijri is on", () => {
  assert.equal(formatDualDate("2026-06-21", { showHijri: true }), "21 Jun 2026 (6 Muharram 1448 AH)");
  assert.equal(formatDualDate("2026-06-21", { showHijri: false }), "21 Jun 2026");
});

test("Arabic form and invalid input", () => {
  assert.match(formatHijri("2026-06-21", "ar"), /محرم/);
  assert.match(formatDualDate("2026-06-21", { showHijri: true, lang: "ar" }), /1448/);
  assert.equal(formatDualDate("2026-02-30", { showHijri: true }), "");
  assert.equal(formatHijri(null), "");
});
