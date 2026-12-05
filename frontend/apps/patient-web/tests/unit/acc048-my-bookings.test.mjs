// ACC-048: pure logic of my bookings (failure mapping, SSE parsing, catalogue) and the page rules.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { failureOf, parseSse, meApi, MeError } = await import("../../app/lib/meApi.ts");

test("failure mapping follows the edge codes", () => {
  assert.equal(failureOf(401, "INVALID_CODE"), "wrong_code");
  assert.equal(failureOf(401, "UNAUTHENTICATED"), "unauthenticated");
  assert.equal(failureOf(409, "SLOT_TAKEN"), "slot_taken");
  assert.equal(failureOf(422, "INSIDE_CANCELLATION_WINDOW"), "inside_window");
  assert.equal(failureOf(404, "NOT_FOUND"), "not_found");
  assert.equal(failureOf(429, null), "too_many");
  assert.equal(failureOf(503, "UNAVAILABLE"), "network");
});
test("SSE parser returns complete events, keeps the tail and skips keep-alives", () => {
  const a = parseSse('event:queue\ndata:{"items":[{"appointmentRef":"a","position":2,"rangeLabel":"x"}],"v":1}\n\n: keep-alive\n\nevent:queue\ndata:{"items":[');
  assert.equal(a.events.length, 1);
  assert.equal(a.events[0].items[0].position, 2);
  assert.match(a.rest, /^event:queue/);
});
test("cancel sends the bearer, the key and only the reason code; a 422 is inside_window", async () => {
  const seen = [];
  const f = async (url, init) => { seen.push([url, init]); return new Response(JSON.stringify({ code: "INSIDE_CANCELLATION_WINDOW" }), { status: 422 }); };
  await assert.rejects(meApi(f).cancel("S", "ref-1", "illness", "k1"), (e) => e instanceof MeError && e.failure === "inside_window");
  const [url, init] = seen[0];
  assert.match(url, /\/me\/appointments\/ref-1\/cancel$/);
  assert.equal(init.headers.get("Authorization"), "Bearer S");
  assert.equal(init.headers.get("Idempotency-Key"), "k1");
  assert.equal(init.body, '{"reasonCode":"illness"}');
  assert.equal(init.credentials, "omit");
});
test("no personal data in any URL the client builds", async () => {
  const urls = [];
  const f = async (url) => { urls.push(url); return new Response("{}", { status: 200 }); };
  const api = meApi(f);
  await api.bookings("S", "past"); await api.reasons("S", "hi"); await api.slots("clinic-a", "d1", "2030-01-01"); await api.requestOtp("clinic-a", "+919876543210");
  assert.ok(urls.every((u) => !u.includes("919876543210") && !u.includes("S?")), urls.join());
});
test("the English catalogue has every key the screen uses", () => {
  const cat = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/patient-me.json", import.meta.url), "utf8"));
  const src = readFileSync(new URL("../../app/components/MyBookings.tsx", import.meta.url), "utf8");
  for (const m of src.matchAll(/\bt\("(me\w+)"/g)) assert.ok(cat[m[1]], m[1]);
});
