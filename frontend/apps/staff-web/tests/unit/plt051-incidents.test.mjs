// PLT-051: countdown, red threshold, urgency order and who sees the close control.
import { test } from "node:test";
import assert from "node:assert/strict";
const { clockState, countdown, worstClock, canClose, NOTIFY_OPTIONS } = await import("../../app/lib/incidents.ts");

const T = Date.parse("2026-12-10T10:00:00Z");
const iso = (h) => new Date(T + h * 3_600_000).toISOString();

test("clock is running until 75% of the window, then red, then overdue; a filing stops it", () => {
  const c = { dueAt: iso(6), state: "running", metAt: null };
  assert.equal(clockState(iso(0), c, T + 4.4 * 3_600_000), "running");
  assert.equal(clockState(iso(0), c, T + 4.5 * 3_600_000), "red");
  assert.equal(clockState(iso(0), c, T + 6 * 3_600_000), "overdue");
  assert.equal(clockState(iso(0), { ...c, metAt: iso(5) }, T + 9 * 3_600_000), "met");
  assert.equal(clockState(iso(0), { ...c, metAt: iso(7) }, T + 9 * 3_600_000), "met_late");
  assert.equal(clockState(iso(0), { dueAt: iso(72), state: "running", metAt: null }, T + 54 * 3_600_000), "red");
});

test("countdown text", () => {
  assert.equal(countdown("running", iso(6), T + 3_600_000), "5h 0m left");
  assert.equal(countdown("red", iso(6), T + 5.75 * 3_600_000), "15m left");
  assert.equal(countdown("overdue", iso(6), T + 7 * 3_600_000 + 3 * 60_000), "overdue by 1h 3m");
  assert.equal(countdown("met", iso(6), T), "Filed in time");
});

test("worst clock is the most urgent; none gives null", () => {
  const a = { key: "cert_in", dueAt: iso(6), state: "met" }, b = { key: "dpdp_board", dueAt: iso(72), state: "red" };
  assert.equal(worstClock([a, b]).key, "dpdp_board");
  assert.equal(worstClock([{ ...a, state: "overdue" }, b]).key, "cert_in");
  assert.equal(worstClock([]), null);
  assert.equal(worstClock(undefined), null);
});

test("only the compliance DPO with incidents:manage sees close; every notify option names a template and channel", () => {
  assert.equal(canClose(["incidents:manage"], "compliance_dpo"), true);
  assert.equal(canClose(["incidents:manage"], "super_admin"), false);
  assert.equal(canClose(["incidents:view"], "compliance_dpo"), false);
  assert.equal(canClose(undefined, "compliance_dpo"), false);
  for (const o of NOTIFY_OPTIONS) assert.ok(o.templateId && o.channel && o.recipientType);
});
