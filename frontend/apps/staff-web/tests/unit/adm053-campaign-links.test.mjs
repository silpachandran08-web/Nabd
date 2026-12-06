// ADM-053: the campaign link form checks channel, tag and promo before the server does; the screen exists only with setup:edit and the link holds no patient data.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const m = await import("../../app/components/growth/campaignLinks.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");

test("the first broken rule is named; the promo code is optional", () => {
  assert.equal(m.draftProblem(m.emptyDraft), "channel");
  assert.equal(m.draftProblem({ channel: "instagram", tag: "I", promo: "" }), "tag");
  assert.equal(m.draftProblem({ channel: "instagram", tag: "IG Oct", promo: "" }), "tag");
  assert.equal(m.draftProblem({ channel: "instagram", tag: "IG-Oct", promo: "x" }), "promo");
  assert.equal(m.draftProblem({ channel: "instagram", tag: "IG-Oct", promo: "" }), null);
  assert.equal(m.draftProblem({ channel: "tiktok", tag: "TT-1", promo: "SKIN10" }), null);
});

test("the request trims, drops an empty promo and carries nothing else", () => {
  assert.deepEqual(m.toRequest({ channel: "instagram", tag: " IG-Oct ", promo: " " }), { channel: "instagram", tag: "IG-Oct" });
  assert.deepEqual(m.toRequest({ channel: "snapchat", tag: "SC-1", promo: "SKIN10" }), { channel: "snapchat", tag: "SC-1", promoCode: "SKIN10" });
  assert.deepEqual([...m.CHANNELS], ["instagram", "tiktok", "snapchat", "other"]);
});

test("the Growth page mounts the links panel only with setup:edit", () => {
  const page = src("(clinic)/growth/page.tsx");
  assert.match(page, /links = can\("setup:edit"\)/);
  assert.match(page, /\{links && <CampaignLinksPanel \/>\}/);
});

test("the panel has loading, empty and error states and sends an idempotency key", () => {
  const p = src("components/growth/CampaignLinksPanel.tsx");
  assert.match(p, /<Skeleton/); assert.match(p, /<EmptyState/); assert.match(p, /<ErrorState/);
  assert.match(p, /idempotencyKey/);
});
