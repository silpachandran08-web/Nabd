// ACC-050: find a doctor and book. Pure logic: failure mapping, search address, messages, slug/id guards, no PHI in URLs.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { failureOfStatus, searchUrl, SLUG, UUID_RE, findApi, FindApiError } = await import("../../app/lib/findApi.ts");
const { findMessagesFor } = await import("../../app/lib/findMessages.ts");

test("failure mapping: wrong or unknown code is one answer; slot taken and not registered are specific", () => {
  assert.equal(failureOfStatus(401, "INVALID_CODE"), "wrong_code");
  assert.equal(failureOfStatus(429, null), "rate_limited");
  assert.equal(failureOfStatus(409, "SLOT_TAKEN"), "slot_taken");
  assert.equal(failureOfStatus(409, "NOT_REGISTERED"), "not_registered");
  assert.equal(failureOfStatus(404, null), "not_found");
  assert.equal(failureOfStatus(503, null), "network");
});
test("the search address carries only the search terms, never a phone or code", () => {
  assert.equal(searchUrl({ specialty: "derm", lang: "hi" }), "/public/v1/search?specialty=derm&lang=hi&limit=20");
  assert.match(searchUrl({ q: "fever", cursor: "MjA" }), /q=fever&cursor=MjA&limit=20/);
});
test("slug and doctor id guards", () => {
  assert.ok(SLUG.test("clinic-a1"));
  assert.ok(!SLUG.test("../etc") && !SLUG.test("-bad-") && !SLUG.test("A"));
  assert.ok(UUID_RE.test("123e4567-e89b-12d3-a456-426614174000") && !UUID_RE.test("x"));
});
test("book sends the session as a Bearer header, an Idempotency-Key, and no phone in the URL", async () => {
  const seen = [];
  const f = async (url, init) => { seen.push({ url, init }); return new Response(JSON.stringify({ status: "confirmed" }), { status: 201 }); };
  await findApi(f).book({ siteSlug: "clinic-a1", doctorId: "d", slotStart: "2030-01-01T09:00:00Z" }, "sess", "key-1");
  assert.equal(seen[0].init.headers.get("Authorization"), "Bearer sess");
  assert.equal(seen[0].init.headers.get("Idempotency-Key"), "key-1");
  assert.equal(seen[0].init.referrerPolicy, "no-referrer");
  assert.doesNotMatch(seen[0].url, /\?/);
});
test("a 409 SLOT_TAKEN and a network error surface as typed failures", async () => {
  const taken = async () => new Response(JSON.stringify({ code: "SLOT_TAKEN" }), { status: 409 });
  await assert.rejects(findApi(taken).book({ siteSlug: "s", doctorId: "d", slotStart: "x" }, "s", "k"), (e) => e instanceof FindApiError && e.failure === "slot_taken");
  const down = async () => { throw new Error("x"); };
  await assert.rejects(findApi(down).site("clinic-a1"), (e) => e.failure === "network");
});
test("Hindi has every English key; other languages fall back to English", () => {
  const en = findMessagesFor("en"), hi = findMessagesFor("hi");
  assert.deepEqual(Object.keys(hi).sort(), Object.keys(en).sort());
  assert.equal(findMessagesFor("ta"), en);
  assert.ok(Object.values(hi).every((v) => v.length > 0));
});
test("pages never read a symptom or phone from the address", () => {
  const src = ["../../app/components/FindSearch.tsx", "../../app/components/BookDoctor.tsx", "../../app/find/page.tsx"].map((p) => readFileSync(new URL(p, import.meta.url), "utf8")).join("\n");
  assert.doesNotMatch(src, /searchParams|useSearchParams|router\.(push|replace)|localStorage|sessionStorage/);
});
