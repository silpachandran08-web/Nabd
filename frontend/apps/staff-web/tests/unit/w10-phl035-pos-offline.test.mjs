// PHL-035: the counter's offline copy: snapshot folding (full, delta, deletes), staleness, FEFO on the copy, what stays online, the pill.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { applySnapshot, copyRows, FULL_EVERY_MS, isStale, offlineBlock, pickFefo, pillState, saleDay, sellableBatches, sinceSeq, STALE_MS } from "../../app/(clinic)/pharmacy/pos/posOffline.ts";
import { addItem } from "../../app/(clinic)/pharmacy/pos/posCart.ts";
import { buildIndex } from "../../app/(clinic)/pharmacy/pos/posIndex.ts";

const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const T = "tenant-a";
const H = 3600_000;
const item = (n, over = {}) => ({ id: `i${n}`, code: `PHM-${n}`, name: `Item ${String(n).padStart(5, "0")}`, generic: "Generic", gtin: null, class: "OTC", isRx: false, onHand: 10, ...over });
const batch = (n, itemId, over = {}) => ({ id: `b${n}`, itemId, batchNo: `B${n}`, expiryDate: "2027-06-30", mrp: 12, qtyOnHand: 5, status: "active", ...over });
const price = (itemId, over = {}) => ({ itemId, price: 30, mrp: 35, taxRatePercent: 12, taxCategory: null, taxInclusive: false, zeroRated: false, hsnCode: null, effectiveFrom: "2020-01-01", effectiveTo: null, ...over });
const rules = [{ class: "OTC", label: "OTC", requiresRx: false, register: null, ackRequired: false, pharmacistWarning: false },
  { class: "IN_H1", label: "H1", requiresRx: true, register: "H1", ackRequired: true, pharmacistWarning: true }];
const snap = (over = {}) => ({ seq: 100, full: true, items: [], batches: [], prices: [], rules, deletes: { items: [], batches: [] }, ...over });
const NOW = Date.parse("2026-12-05T10:00:00Z");

test("full snapshot replaces the copy; a delta upserts and honours deletes (items drop their batches and prices)", () => {
  const full = applySnapshot(null, snap({ items: [item(1), item(2)], batches: [batch(1, "i1"), batch(2, "i2")], prices: [price("i1"), price("i2")] }), T, NOW);
  assert.deepEqual(Object.keys(full.items).sort(), ["i1", "i2"]);
  assert.equal(full.seq, 100); assert.equal(full.fullAt, NOW);
  const d = applySnapshot(full, snap({ full: false, seq: 140, items: [item(1, { name: "Renamed" }), item(3)], batches: [batch(3, "i3"), batch(1, "i1", { qtyOnHand: 2 })],
    prices: [price("i1", { price: 45 }), price("i3")], deletes: { items: ["i2"], batches: [] } }), T, NOW + H);
  assert.equal(d.items.i1.name, "Renamed"); assert.ok(d.items.i3); assert.equal(d.items.i2, undefined);
  assert.equal(d.prices.i1.price, 45); assert.equal(d.prices.i2, undefined);
  assert.equal(d.batches.b2, undefined, "a deleted item's batch is never sold");
  assert.equal(d.batches.b1.qtyOnHand, 2); assert.ok(d.batches.b3);
  assert.equal(d.seq, 140); assert.equal(d.fullAt, NOW, "a delta does not make the copy 'fully fresh'"); assert.equal(d.syncedAt, NOW + H);
  const d2 = applySnapshot(d, snap({ full: false, seq: 150, deletes: { items: [], batches: ["b3"] } }), T, NOW + 2 * H);
  assert.equal(d2.batches.b3, undefined);
  assert.ok(d2.items.i3, "a quarantined batch drops, the item stays");
});

test("another clinic's copy is never merged into: a tenant mismatch starts over", () => {
  const a = applySnapshot(null, snap({ items: [item(1)] }), T, NOW);
  const b = applySnapshot(a, snap({ full: false, seq: 120, items: [item(9)] }), "tenant-b", NOW);
  assert.deepEqual(Object.keys(b.items), ["i9"]);
});

test("the cursor is 0 (full) without a copy or when the last full snapshot is older than 12 h", () => {
  const c = applySnapshot(null, snap({ seq: 77, items: [item(1)] }), T, NOW);
  assert.equal(sinceSeq(null, NOW), 0);
  assert.equal(sinceSeq(c, NOW + H), 77);
  assert.equal(sinceSeq(c, NOW + FULL_EVERY_MS + 1), 0);
});

test("AC4: a copy older than 24 h is stale (boundary), a fresh one is not", () => {
  const c = applySnapshot(null, snap(), T, NOW);
  assert.equal(isStale(c, NOW + STALE_MS), false);
  assert.equal(isStale(c, NOW + STALE_MS + 1), true);
  assert.equal(isStale(c, NOW - 5000), false, "a clock set back is not 'newer than fresh'");
});

test("expired batches are refused by the clinic date, and a clock set back cannot revive them", () => {
  const c = applySnapshot(null, snap({ items: [item(1)], batches: [batch(1, "i1", { expiryDate: "2026-12-04" }), batch(2, "i1", { expiryDate: "2026-12-05" }), batch(3, "i1", { expiryDate: null }),
    batch(4, "i1", { status: "quarantined" }), batch(5, "i1", { qtyOnHand: 0 })] }), T, NOW);
  assert.deepEqual(sellableBatches(c, "i1", "2026-12-05").map((b) => b.id).sort(), ["b2", "b3"], "expiring today is still sellable, like the server");
  assert.equal(saleDay("2026-01-01", "2026-12-05"), "2026-12-05");
  assert.equal(saleDay("2026-12-06", "2026-12-05"), "2026-12-06");
});

test("AC1: FEFO on the copy: first expiry first, unknown expiry last, splits across batches, null when short", () => {
  const bs = [batch(1, "i1", { expiryDate: "2027-09-30", qtyOnHand: 4 }), batch(2, "i1", { expiryDate: "2027-03-31", qtyOnHand: 3 }), batch(3, "i1", { expiryDate: null, qtyOnHand: 10 })];
  assert.deepEqual(pickFefo(bs, 5), [{ batchId: "b2", qty: 3, expiryDate: "2027-03-31" }, { batchId: "b1", qty: 2, expiryDate: "2027-09-30" }]);
  assert.equal(pickFefo(bs, 17)?.at(-1).batchId, "b3");
  assert.equal(pickFefo(bs, 18), null);
});

test("clinical safety: Rx, scheduled, unknown-class, unpriced and out-of-dates items cannot be sold from the copy", () => {
  const items = [item(1), item(2, { isRx: true }), item(3, { class: "IN_H1" }), item(4, { class: "ZZ_NEW" }), item(5), item(6), item(7)];
  const prices = [price("i1"), price("i2"), price("i3"), price("i4"), price("i6", { effectiveFrom: "2026-12-06" }), price("i7", { effectiveTo: "2026-12-04" })];
  const c = applySnapshot(null, snap({ items, prices }), T, NOW);
  const b = (n) => offlineBlock(c, c.items[`i${n}`], "2026-12-05");
  assert.equal(b(1), null);
  assert.equal(b(2), "rx"); assert.equal(b(3), "rx"); assert.equal(b(4), "rx", "a class with no rule row fails closed");
  assert.equal(b(5), "price", "no price row"); assert.equal(b(6), "price", "not yet effective"); assert.equal(b(7), "price", "no longer effective");
});

test("a blocked item is never added to the cart", () => {
  const ix = buildIndex([{ id: "i1", code: "C1", name: "Azee", class: "IN_H1", isRx: true, price: 10, onHand: 5 }]);
  ix.items[0].blocked = "rx";
  const r = addItem([], ix.items[0]);
  assert.equal(r.added, false); assert.deepEqual(r.cart, []);
});

test("on-hand: batch-tracked clinics sell only unexpired active batch stock; a clinic with no batches uses the item figure", () => {
  const tracked = applySnapshot(null, snap({ items: [item(1, { onHand: 99 }), item(2, { onHand: 8 })], batches: [batch(1, "i1", { qtyOnHand: 4 }), batch(2, "i1", { expiryDate: "2026-01-01", qtyOnHand: 50 })] }), T, NOW);
  const r = Object.fromEntries(copyRows(tracked, "2026-12-05").map((x) => [x.id, x.onHand]));
  assert.deepEqual(r, { i1: 4, i2: 0 }, "the cached sum (99) is not trusted; an item with no sellable batch has none");
  const shelf = applySnapshot(null, snap({ items: [item(1, { onHand: 7 })] }), T, NOW);
  assert.equal(copyRows(shelf, "2026-12-05")[0].onHand, 7);
});

test("AC5: the pill follows what the sync did, not navigator.onLine", () => {
  const c = applySnapshot(null, snap(), T, NOW);
  assert.equal(pillState(c, { syncing: true, lastFailed: true }, NOW), "syncing");
  assert.equal(pillState(c, { syncing: false, lastFailed: false }, NOW + H), "synced");
  assert.equal(pillState(c, { syncing: false, lastFailed: true }, NOW + H), "offline");
  assert.equal(pillState(c, { syncing: false, lastFailed: true }, NOW + 25 * H), "stale");
  assert.equal(pillState(c, { syncing: false, lastFailed: false }, NOW + 25 * H), "stale");
  assert.equal(pillState(null, { syncing: false, lastFailed: true }, NOW), "offline");
  assert.equal(pillState(null, { syncing: false, lastFailed: false }, NOW), "none");
});

test("AC2: 5,000 items and 20,000 batches: the full snapshot is under 60 s at 2 Mbps and folding is fast; a delta folds in well under 5 s", () => {
  const items = Array.from({ length: 5000 }, (_, n) => item(n, { gtin: String(8900000000000 + n) }));
  const batches = Array.from({ length: 20000 }, (_, n) => batch(n, `i${n % 5000}`));
  const prices = items.map((i) => price(i.id));
  const s = snap({ items, batches, prices, seq: 25000 });
  const seconds = (Buffer.byteLength(JSON.stringify(s)) * 8) / 2_000_000;
  assert.ok(seconds < 60, `download at 2 Mbps takes ${seconds.toFixed(1)} s`);
  const t0 = performance.now();
  const c = applySnapshot(null, s, T, NOW);
  const d = applySnapshot(c, snap({ full: false, seq: 25010, items: [item(1, { name: "Changed" })], batches: [batch(1, "i1", { qtyOnHand: 1 })], prices: [price("i1", { price: 50 })], deletes: { items: ["i4999"], batches: [] } }), T, NOW + H);
  const ms = performance.now() - t0;
  assert.equal(Object.keys(d.items).length, 4999);
  assert.ok(ms < 5000, `fold took ${ms.toFixed(0)} ms`);
});

test("AC3 and NFR: sign-out deletes the database; the copy is AES-GCM sealed with the session key and holds no customer data", () => {
  assert.match(src("lib/idleLock.ts"), /await clearPosCopy\(\)/);
  const store = src("(clinic)/pharmacy/pos/posCopyStore.ts");
  assert.match(store, /indexedDB\.deleteDatabase\(DB\)/);
  assert.match(store, /name: "AES-GCM"/);
  assert.match(store, /sessionCryptoKey/);
  assert.doesNotMatch(store, /localStorage/);
  assert.doesNotMatch(src("(clinic)/pharmacy/pos/posOffline.ts"), /patient|customer|phone/i);
});

test("screen: the offline path holds payment (absent, not disabled), keeps Rx on the server and shows the stale hold", () => {
  const s = src("(clinic)/pharmacy/pos/PosScreen.tsx");
  assert.match(s, /!offline && \(\s*\n\s*<button ref=\{payRef\}/);
  assert.match(s, /if \(invoice \|\| offline \|\|/);
  assert.match(s, /if \(busy \|\| offline \|\|/);
  assert.match(s, /pos-stale-held/);
  assert.match(s, /\/pharmacy\/sync\/snapshot\?sinceSeq=/);
});
