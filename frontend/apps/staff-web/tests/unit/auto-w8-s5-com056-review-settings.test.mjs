// COM-056: the review settings form checks the link host, the ranges and the risk confirmation before the server does.
import { test } from "node:test";
import assert from "node:assert/strict";
const m = await import("../../app/(clinic)/setup/reviewSettings.ts");

const ok = { url: "https://search.google.com/local/writereview?placeid=ChIJx", delay: 120, cap: 6, gating: false, riskConfirmed: false };
test("a Google https link, or an empty one, is valid; other schemes, hosts and credentials are not", () => {
  for (const v of [ok.url, "https://g.page/clinic/review", "https://maps.app.goo.gl/abc", ""]) assert.equal(m.validLink(v), true, v);
  for (const v of ["http://g.page/x", "https://evil.example/x", "javascript:alert(1)", "not a url", "https://u@g.page/x"]) assert.equal(m.validLink(v), false, v);
});
test("ranges: delay 0-10080 minutes, cap 1-24 months", () => {
  assert.equal(m.invalidReason(ok), null);
  assert.equal(m.invalidReason({ ...ok, delay: -1 }), "delay");
  assert.equal(m.invalidReason({ ...ok, delay: 10081 }), "delay");
  assert.equal(m.invalidReason({ ...ok, cap: 0 }), "cap");
  assert.equal(m.invalidReason({ ...ok, url: "https://x.example" }), "link");
});
test("gating needs the risk confirmation; off needs nothing and sends no acknowledgement", () => {
  assert.equal(m.invalidReason({ ...ok, gating: true }), "risk");
  assert.equal(m.invalidReason({ ...ok, gating: true, riskConfirmed: true }), null);
  const now = new Date("2026-12-04T10:00:00Z");
  assert.deepEqual(m.toBody(ok, now).gating, { enabled: false });
  assert.deepEqual(m.toBody({ ...ok, gating: true, riskConfirmed: true }, now).gating, { enabled: true, riskAcknowledgedAt: "2026-12-04T10:00:00.000Z" });
  assert.equal(m.toBody({ ...ok, url: "  " }, now).googleReviewUrl, null);
});
