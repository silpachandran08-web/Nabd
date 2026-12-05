// W10 QA-B (independent) PHL-035: fail-closed edges of the offline copy.
import { test } from "node:test";
import assert from "node:assert/strict";
import { applySnapshot, copyAgeMs, copyRows, isStale, offlineBlock, pickFefo, pillState, saleDay, sellableBatches, sinceSeq, STALE_MS, FULL_EVERY_MS } from "../../app/(clinic)/pharmacy/pos/posOffline.ts";

const item = (id, over = {}) => ({ id, code: id, name: id, generic: null, gtin: null, class: "OTC", isRx: false, onHand: 9, ...over });
const batch = (id, itemId, over = {}) => ({ id, itemId, batchNo: id, expiryDate: "2027-01-01", mrp: 1, qtyOnHand: 3, status: "active", ...over });
const price = (itemId, over = {}) => ({ itemId, price: 10, mrp: 10, taxRatePercent: 5, taxCategory: null, taxInclusive: false, zeroRated: false, hsnCode: null, effectiveFrom: "2020-01-01", effectiveTo: null, ...over });
const rules = [{ class: "OTC", label: "OTC", requiresRx: false, register: null, ackRequired: false, pharmacistWarning: false },
  { class: "IN_X", label: "X", requiresRx: true, register: "X", ackRequired: true, pharmacistWarning: true },
  { class: "SA_SEMI", label: "semi", requiresRx: false, register: null, ackRequired: false, pharmacistWarning: true }];
const snap = (o = {}) => ({ seq: 1, full: true, items: [], batches: [], prices: [], rules, deletes: { items: [], batches: [] }, ...o });
const NOW = Date.parse("2026-12-05T10:00:00Z");

test("stale boundary: exactly 24 h is fresh, 24 h + 1 ms is stale; pill never reports synced when stale", () => {
  const c = applySnapshot(null, snap(), "t", NOW);
  assert.equal(isStale(c, NOW + STALE_MS), false);
  assert.equal(isStale(c, NOW + STALE_MS + 1), true);
  assert.equal(pillState(c, { syncing: false, lastFailed: false }, NOW + STALE_MS + 1), "stale");
  assert.equal(copyAgeMs(c, NOW - 5000), 0, "a clock set back never gives a negative age");
});

test("a copy older than 12 h forces a full snapshot (bounds the delta miss); no copy = full", () => {
  const c = applySnapshot(null, snap({ seq: 77 }), "t", NOW);
  assert.equal(sinceSeq(null, NOW), 0);
  assert.equal(sinceSeq(c, NOW + FULL_EVERY_MS), 77);
  assert.equal(sinceSeq(c, NOW + FULL_EVERY_MS + 1), 0);
});

test("a delta onto another tenant's copy never merges: it starts from the delta only", () => {
  const a = applySnapshot(null, snap({ items: [item("a1")] }), "tenant-a", NOW);
  const b = applySnapshot(a, snap({ full: false, items: [item("b1")] }), "tenant-b", NOW);
  assert.deepEqual(Object.keys(b.items), ["b1"]);
  assert.equal(b.tenantId, "tenant-b");
});

test("controlled, scheduled, unknown-class and Rx items are blocked offline; OTC needs a price in its dates", () => {
  const c = applySnapshot(null, snap({ items: [item("x", { class: "IN_X", isRx: true }), item("semi", { class: "SA_SEMI" }), item("mystery", { class: "ZZ" }),
    item("rxflag", { isRx: true }), item("otc"), item("noprice"), item("future"), item("expired")],
    prices: [price("x"), price("semi"), price("mystery"), price("rxflag"), price("otc"), price("future", { effectiveFrom: "2027-01-01" }), price("expired", { effectiveTo: "2026-01-01" })] }), "t", NOW);
  const b = (id) => offlineBlock(c, c.items[id], "2026-12-05");
  assert.equal(b("x"), "rx"); assert.equal(b("semi"), "rx"); assert.equal(b("mystery"), "rx"); assert.equal(b("rxflag"), "rx");
  assert.equal(b("otc"), null);
  assert.equal(b("noprice"), "price"); assert.equal(b("future"), "price"); assert.equal(b("expired"), "price");
});

test("expired, zero-qty, quarantined batches are not sellable; null expiry is; a set-back clock cannot revive an expired batch", () => {
  const c = applySnapshot(null, snap({ items: [item("i")], batches: [batch("exp", "i", { expiryDate: "2026-12-04" }), batch("zero", "i", { qtyOnHand: 0 }),
    batch("q", "i", { status: "quarantined" }), batch("nul", "i", { expiryDate: null }), batch("ok", "i", { expiryDate: "2026-12-05" })] }), "t", NOW);
  assert.deepEqual(sellableBatches(c, "i", "2026-12-05").map((x) => x.id).sort(), ["nul", "ok"]);
  assert.equal(saleDay("2026-01-01", "2026-12-05"), "2026-12-05");
  assert.deepEqual(sellableBatches(c, "i", saleDay("2026-01-01", "2026-12-05")).map((x) => x.id).sort(), ["nul", "ok"]);
  assert.equal(copyRows(c, "2026-12-05")[0].onHand, 6, "on-hand shown is only what sellable batches hold");
});

test("FEFO: insufficient sellable stock returns null (no partial pick); earliest expiry first, unknown last", () => {
  const bs = [batch("late", "i", { expiryDate: "2028-01-01", qtyOnHand: 2 }), batch("none", "i", { expiryDate: null, qtyOnHand: 2 }), batch("soon", "i", { expiryDate: "2026-12-06", qtyOnHand: 2 })];
  assert.deepEqual(pickFefo(bs, 5).map((p) => p.batchId), ["soon", "late", "none"]);
  assert.equal(pickFefo(bs, 7), null);
  assert.deepEqual(pickFefo(bs, 0), []);
});

test("deletes: a batch whose item is deleted, and a batch deleted by id, are gone after a delta", () => {
  const f = applySnapshot(null, snap({ items: [item("i"), item("j")], batches: [batch("bi", "i"), batch("bj", "j"), batch("bj2", "j")], prices: [price("i"), price("j")] }), "t", NOW);
  const d = applySnapshot(f, snap({ full: false, seq: 5, deletes: { items: ["i"], batches: ["bj"] } }), "t", NOW + 1);
  assert.deepEqual(Object.keys(d.batches), ["bj2"]);
  assert.equal(d.prices.i, undefined);
});
