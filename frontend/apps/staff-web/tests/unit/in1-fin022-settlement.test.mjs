// FIN-022: the gateway section of day close, pure model + wiring. Owner side only; exceptions listed, never auto-corrected.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const m = await import("../../app/(clinic)/billing/settlementModel.ts");

const read = (f) => readFileSync(new URL(`../../app/(clinic)/billing/${f}`, import.meta.url), "utf8");
const messages = (lang) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${lang}/billing.json`, import.meta.url), "utf8"));

test("only reports:view with billing:approve sees the section; either alone does not", () => {
  assert.equal(m.canSeeSettlements(["reports:view", "billing:approve"]), true);
  assert.equal(m.canSeeSettlements(["reports:view"]), false);
  assert.equal(m.canSeeSettlements(["billing:approve", "billing:view"]), false);
  assert.match(read("page.tsx"), /canSeeSettlements\(getPermissions\(\)\) && <GatewaySettlement/);
});

test("minor units become major units for the formatter; net must tie to gross less fees less tax", () => {
  assert.equal(m.minorToMajor(117120), 1171.2);
  assert.equal(m.netTies({ grossMinor: 120000, feesMinor: 2400, taxOnFeesMinor: 480, netMinor: 117120 }), true);
  assert.equal(m.netTies({ grossMinor: 120000, feesMinor: 2400, taxOnFeesMinor: 480, netMinor: 117000 }), false);
});

test("activity and attention flags", () => {
  const none = { collectedMinor: 0, collectedCount: 0, refundedMinor: 0, settledNetMinor: 0, settlements: 0, exceptions: 0, unsettled: 0 };
  assert.equal(m.hasGatewayActivity(none), false);
  assert.equal(m.needsAttention(none), false);
  assert.equal(m.hasGatewayActivity({ ...none, collectedCount: 120 }), true);
  assert.equal(m.needsAttention({ ...none, collectedCount: 120, unsettled: 1 }), true);
  assert.equal(m.needsAttention({ ...none, settlements: 1, exceptions: 2 }), true);
});

test("exceptions are every line the matcher did not match", () => {
  const lines = ["matched", "mismatch", "unknown", "pending"].map((matchStatus, i) => ({ lineId: String(i), matchStatus }));
  assert.deepEqual(m.exceptionLines(lines).map((l) => l.matchStatus), ["mismatch", "unknown", "pending"]);
});

test("urls are the settlement endpoints", () => {
  assert.equal(m.settlementsUrl("2026-12-03"), "/billing/settlements?from=2026-12-03&to=2026-12-03");
  assert.equal(m.linesUrl("a b"), "/billing/settlements/a%20b/lines");
  assert.equal(m.UNSETTLED_URL, "/billing/settlements/unsettled");
});

test("the screen has loading, empty and error states, and every string has an en and a hi entry", () => {
  const src = read("GatewaySettlement.tsx");
  for (const k of ["loading", "none", "loadFailed", "noExceptions"]) assert.match(src, new RegExp(`t\\("${k}"\\)`));
  const walk = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? walk(v, `${p}${k}.`) : [`${p}${k}`]));
  const en = walk(messages("en").dayClose.gateway).sort();
  const hi = walk(messages("hi").dayClose.gateway).sort();
  assert.deepEqual(hi, en);
  assert.ok(en.length > 15);
  assert.doesNotMatch(src, /fetch\(|authedFetch/);
});
