// PHL-035: the counter's local copy (items, FEFO batches, prices and tax inputs, schedule rules) and the rules for selling from it.
// Pure (unit-tested). The copy is READ side only: it never decides a legal total or a prescription. Fail closed: anything the
// copy cannot prove safe (Rx or scheduled class, no price, a price outside its dates, an expired batch by THIS device's date,
// a copy older than 24 h) is not sellable offline; the server re-validates every sale when it is sent.
export type SnapItem = { id: string; code: string; name: string; generic: string | null; gtin: string | null; class: string; isRx: boolean; onHand: number };
export type SnapBatch = { id: string; itemId: string; batchNo: string; expiryDate: string | null; mrp: number | null; qtyOnHand: number; status: string };
export type SnapPrice = { itemId: string; price: number; mrp: number | null; taxRatePercent: number; taxCategory: string | null; taxInclusive: boolean; zeroRated: boolean; hsnCode: string | null; effectiveFrom: string; effectiveTo: string | null };
export type SnapRule = { class: string; label: string; requiresRx: boolean; register: string | null; ackRequired: boolean; pharmacistWarning: boolean };
/** GET /pharmacy/sync/snapshot */
export type Snapshot = { seq: number; full: boolean; items: SnapItem[]; batches: SnapBatch[]; prices: SnapPrice[]; rules: SnapRule[]; deletes: { items: string[]; batches: string[] } };

/** What is stored (encrypted) on the device. `tenantId` is checked on read so another clinic's copy is never used. */
export type LocalCopy = {
  tenantId: string; seq: number; syncedAt: number; fullAt: number;
  items: Record<string, SnapItem>; batches: Record<string, SnapBatch>; prices: Record<string, SnapPrice>; rules: SnapRule[];
};

export const STALE_MS = 24 * 3600_000; // acceptance: older than this = "prices may be stale" and the sale is held
/** A full snapshot at least this often: bounds the rows a delta can miss (a transaction that commits below the cursor). */
export const FULL_EVERY_MS = 12 * 3600_000;

const byId = <T extends { id: string }>(rows: readonly T[]) => Object.fromEntries(rows.map((r) => [r.id, r])) as Record<string, T>;

/** Folds a snapshot into the stored copy: full replaces everything, a delta upserts and removes `deletes` (and their batches/prices). */
export function applySnapshot(prev: LocalCopy | null, s: Snapshot, tenantId: string, now: number): LocalCopy {
  if (s.full || !prev || prev.tenantId !== tenantId) {
    return { tenantId, seq: s.seq, syncedAt: now, fullAt: now, items: byId(s.items), batches: byId(s.batches),
      prices: Object.fromEntries(s.prices.map((p) => [p.itemId, p])), rules: s.rules };
  }
  const items = { ...prev.items, ...byId(s.items) };
  const batches = { ...prev.batches, ...byId(s.batches) };
  const prices = { ...prev.prices, ...Object.fromEntries(s.prices.map((p) => [p.itemId, p])) };
  for (const id of s.deletes.items) { delete items[id]; delete prices[id]; }
  for (const id of s.deletes.batches) delete batches[id];
  for (const b of Object.values(batches)) if (!items[b.itemId]) delete batches[b.id]; // a batch of a dropped item is never sold
  return { tenantId, seq: s.seq, syncedAt: now, fullAt: prev.fullAt, items, batches, prices, rules: s.rules };
}

/** The cursor to ask for: 0 (a full snapshot) when there is no copy or its last full snapshot is old. */
export const sinceSeq = (copy: LocalCopy | null, now: number): number => (!copy || now - copy.fullAt > FULL_EVERY_MS ? 0 : copy.seq);
export const copyAgeMs = (copy: LocalCopy, now: number): number => Math.max(0, now - copy.syncedAt);
export const isStale = (copy: LocalCopy, now: number): boolean => copyAgeMs(copy, now) > STALE_MS;

/** Sale on the copy, by the device's clinic-local date (ISO yyyy-mm-dd). */
export function sellableBatches(copy: LocalCopy, itemId: string, today: string): SnapBatch[] {
  return Object.values(copy.batches).filter((b) => b.itemId === itemId && b.status === "active" && b.qtyOnHand > 0 && (b.expiryDate === null || b.expiryDate >= today));
}

export type FefoPick = { batchId: string; qty: number; expiryDate: string | null };
/** First expiry first out (unknown expiry last, ties by id): same order as the server's FefoPicker. null = not enough sellable stock. */
export function pickFefo(batches: readonly SnapBatch[], qty: number): FefoPick[] | null {
  const order = [...batches].sort((a, b) => (a.expiryDate ?? "9999-12-31").localeCompare(b.expiryDate ?? "9999-12-31") || a.id.localeCompare(b.id));
  const picks: FefoPick[] = [];
  let left = qty;
  for (const b of order) {
    if (left <= 0) break;
    const take = Math.min(left, b.qtyOnHand);
    picks.push({ batchId: b.id, qty: take, expiryDate: b.expiryDate });
    left -= take;
  }
  return left > 0 ? null : picks;
}

export type Blocked = "rx" | "price";
/**
 * Why an item cannot be sold from the copy, or null. Rx-only, scheduled or controlled classes and anything whose class has no rule
 * row stay online (the Rx gate, the quantity ledger and the controlled register are server checks). A price must exist and be
 * in its effective dates on this device's date.
 */
export function offlineBlock(copy: LocalCopy, item: SnapItem, today: string): Blocked | null {
  const rule = copy.rules.find((r) => r.class === item.class);
  if (item.isRx || (!rule && item.class !== "OTC") || (rule && (rule.requiresRx || rule.register || rule.ackRequired || rule.pharmacistWarning))) return "rx";
  const p = copy.prices[item.id];
  if (!p || p.effectiveFrom > today || (p.effectiveTo !== null && p.effectiveTo < today)) return "price";
  return null;
}

/**
 * The counter's rows from the copy, for `buildIndex`. Batch-tracked clinics (the copy holds batches) sell only what an unexpired
 * active batch holds; a clinic with no batch rows (Hybrid shelf) uses the item's on-hand figure.
 */
export function copyRows(copy: LocalCopy, today: string) {
  const tracked = Object.keys(copy.batches).length > 0;
  return Object.values(copy.items).sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id)).map((i) => ({
    id: i.id, code: i.code, name: i.name, generic: i.generic ?? undefined, gtin: i.gtin ?? undefined, price: copy.prices[i.id]?.price ?? 0, class: i.class, isRx: i.isRx,
    onHand: tracked ? sellableBatches(copy, i.id, today).reduce((n, b) => n + b.qtyOnHand, 0) : i.onHand,
  }));
}

export type PillState = "syncing" | "synced" | "stale" | "offline" | "none";
/**
 * The pill is what the sync actually did, not navigator.onLine: syncing while a request is out, offline when the last attempt
 * failed, stale when the copy is older than 24 h, synced otherwise. `queued` is the offline sale queue (the write side is a later
 * story, so 0 today) and shows as "n bills queued".
 */
export function pillState(copy: LocalCopy | null, s: { syncing: boolean; lastFailed: boolean }, now: number): PillState {
  if (s.syncing) return "syncing";
  if (!copy) return s.lastFailed ? "offline" : "none";
  if (s.lastFailed) return isStale(copy, now) ? "stale" : "offline";
  return isStale(copy, now) ? "stale" : "synced";
}
/** A device clock set back must not revive an expired batch: the later of today and the day of the last sync (both clinic-local ISO dates). */
export const saleDay = (today: string, syncDay: string): string => (today > syncDay ? today : syncDay);

/**
 * PHL-038: what an offline bill may take. Cash, or "UPI - verify later" (the customer's UPI reference is required and the bill stays due until
 * the money is confirmed). Card and confirmed UPI are shown disabled: nothing offline can confirm them. The server refuses any other method.
 */
export type OfflineMethod = { method: "cash" | "upi_unverified" | "card"; enabled: boolean; needsReference: boolean };
export const offlinePaymentMethods = (): OfflineMethod[] => [
  { method: "cash", enabled: true, needsReference: false },
  { method: "upi_unverified", enabled: true, needsReference: true },
  { method: "card", enabled: false, needsReference: false },
];
export const offlinePaymentOk = (method: string, reference: string): boolean => {
  const m = offlinePaymentMethods().find((x) => x.method === method);
  return !!m && m.enabled && (!m.needsReference || reference.trim().length > 0);
};
