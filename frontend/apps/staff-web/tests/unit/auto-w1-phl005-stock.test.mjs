import test from "node:test";
import assert from "node:assert/strict";
import { daysTo, expiryInput, expiryLabel, expiryTone, stockQuery } from "../../app/lib/pharmacyStock.ts";

test("expiry label is month/year and flags the migrated OPENING batch", () => {
  assert.equal(expiryLabel("2027-06-30"), "06/2027");
  assert.equal(expiryLabel(null), "Expiry unknown");
});

test("expiry tone: expired, soon, ok, unknown", () => {
  assert.equal(daysTo("2026-12-10", "2026-12-04"), 6);
  assert.equal(expiryTone("2026-12-03", "2026-12-04"), "expired");
  assert.equal(expiryTone("2026-12-04", "2026-12-04"), "soon"); // sellable through its expiry date
  assert.equal(expiryTone("2027-06-30", "2026-12-04"), "ok");
  assert.equal(expiryTone(null, "2026-12-04"), "unknown");
});

test("expiry input accepts a month or a date only", () => {
  assert.equal(expiryInput("2027-06"), "2027-06");
  assert.equal(expiryInput("2027-06-30"), "2027-06-30");
  assert.equal(expiryInput("06/2027"), null);
  assert.equal(expiryInput("2027-13"), null);
});

test("stock query carries only valid filters", () => {
  assert.equal(stockQuery("", "", null), "limit=50");
  assert.equal(stockQuery(" para ", "30", "abc"), "limit=50&q=para&expiringWithinDays=30&cursor=abc");
  assert.equal(stockQuery("", "x1", null), "limit=50");
});
