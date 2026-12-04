import test from "node:test";
import assert from "node:assert/strict";
import { eventsQuery, exportBody, lastDays, periodBounds, tooLong, exportFileName } from "../../app/(clinic)/compliance/auditTrailRules.ts";

const f = (over = {}) => ({ subject: { type: "all" }, kind: "all", action: "", period: { from: "2026-11-01", to: "2026-11-30" }, ...over });

test("patient filter, kind and action reach the query; ids only", () => {
  const q = new URLSearchParams(eventsQuery(f({ subject: { type: "patient", id: "p1" }, kind: "read", action: " patient.updated " })));
  assert.equal(q.get("patientId"), "p1");
  assert.equal(q.get("kind"), "read");
  assert.equal(q.get("action"), "patient.updated");
  assert.equal(q.get("limit"), "50");
});
test("to is the start of the day after the last day (inclusive end)", () => {
  const b = periodBounds({ from: "2026-11-01", to: "2026-11-30" });
  assert.equal(new Date(b.to).getTime() - new Date(b.from).getTime(), 30 * 86_400_000);
});
test("reversed or empty period gives no query", () => {
  assert.equal(eventsQuery(f({ period: { from: "2026-12-01", to: "2026-11-01" } })), null);
  assert.equal(exportBody(f({ period: { from: "", to: "" } })), null);
});
test("13 month cap", () => {
  assert.equal(tooLong({ from: "2025-01-01", to: "2026-02-28" }), true);
  assert.equal(tooLong(lastDays(365, new Date("2026-12-04T10:00:00"))), false);
});
test("cursor and export body", () => {
  assert.equal(new URLSearchParams(eventsQuery(f(), "abc")).get("cursor"), "abc");
  const b = exportBody(f({ subject: { type: "staff", id: "s1" } }));
  assert.equal(b.format, "csv");
  assert.equal(b.filters.actorId, "s1");
  assert.equal(exportFileName({ from: "a", to: "b" }), "audit-a-to-b.csv");
});
