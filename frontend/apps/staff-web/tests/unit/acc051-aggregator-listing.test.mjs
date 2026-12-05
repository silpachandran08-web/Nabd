// ACC-051: the listing switch model, and that the control exists only behind setup:edit.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { flip, listingView } = await import("../../app/lib/aggregatorListing.ts");

test("a clinic that is off offers to list, one that is on offers to remove", () => {
  assert.deepEqual(listingView({ listed: false, changedAt: null, effectiveBy: null }), { state: "off", action: "turnOn", changedAt: null });
  assert.equal(listingView({ listed: true, changedAt: "2026-12-05T10:00:00Z", effectiveBy: null }).action, "turnOff");
});

test("flip asks for the opposite state only", () => {
  assert.deepEqual(flip({ listed: false, changedAt: null, effectiveBy: null }), { listed: true });
  assert.deepEqual(flip({ listed: true, changedAt: null, effectiveBy: null }), { listed: false });
});

test("the card is rendered only inside the setup:edit gate (absent, not disabled)", () => {
  const card = readFileSync(new URL("../../app/components/bookingpage/AggregatorListingCard.tsx", import.meta.url), "utf8");
  const page = readFileSync(new URL("../../app/components/bookingpage/OwnerBookingPage.tsx", import.meta.url), "utf8");
  assert.match(page, /<Can permission="setup:edit">\s*<AggregatorListingCard \/>/);
  assert.doesNotMatch(card, /disabled=\{!may/);
});
