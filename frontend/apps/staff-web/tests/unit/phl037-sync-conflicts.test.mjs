// PHL-037: the offline-sync conflicts inbox: plain-language summaries, the suggested action's default resolution and the live route.
import { test } from "node:test";
import assert from "node:assert/strict";
const { summary, DEFAULT_RESOLUTION, ACTION_LABEL, TYPE_LABEL } = await import("../../app/lib/syncConflicts.ts");
const { resourcesFor } = await import("../../../../packages/api-client/sse/patch.ts");

const base = { id: "1", invoiceId: "i", invoiceNumber: "INV-1", severity: "medium", status: "open", raisedAt: "2026-01-01T00:00:00Z", dueAt: null, overdue: false,
  resolvedBy: null, resolvedAt: null, resolution: null, resolutionNote: null };

test("an oversold conflict reads 'Oversold 4' with the item and counts", () => {
  const c = { ...base, type: "oversold", suggestedAction: "count_shelf", details: { totalShort: 4, lines: [{ chargeCode: "PH-1", billedQty: 10, shortQty: 4 }] } };
  assert.match(summary(c), /^Oversold 4/);
  assert.match(summary(c), /PH-1: billed 10, short 4/);
  assert.equal(ACTION_LABEL[c.suggestedAction], "Count the shelf");
  assert.equal(DEFAULT_RESOLUTION[c.suggestedAction], "counted");
});

test("a price conflict shows both prices and the difference", () => {
  const c = { ...base, type: "price_changed", suggestedAction: "review_price_list", details: { lines: [{ chargeCode: "PH-1", deviceUnitPrice: 90, serverUnitPrice: 100, difference: 10 }] } };
  assert.equal(summary(c), "PH-1: device 90, price list 100, difference 10");
});

test("every conflict type has a label and every suggested action a label and a default resolution", () => {
  for (const t of ["oversold", "price_changed", "expired_batch", "rx_unlinked", "rx_already_dispensed"]) assert.ok(TYPE_LABEL[t], t);
  for (const a of ["count_shelf", "review_price_list", "quarantine_batch", "attest_prescription", "review_prescription"]) {
    assert.ok(ACTION_LABEL[a], a);
    assert.ok(DEFAULT_RESOLUTION[a], a);
  }
  assert.equal(DEFAULT_RESOLUTION.attest_prescription, "attested");
});

test("the raised event refreshes the inbox", () => {
  assert.deepEqual(resourcesFor("pharmacy.sync.conflict_raised.v1"), ["pharmacy-sync"]);
});
