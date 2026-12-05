// PHL-035: the counter's local copy in IndexedDB, one record per clinic, AES-GCM sealed with the per-session key (draftStore's
// sessionCryptoKey: gone with the tab and on sign-out). Sign-out deletes the whole database (idleLock.clearLocalSessionData).
// Every call swallows storage errors: no storage or no WebCrypto means no offline copy, never a plaintext one.
// No customer data is stored: only what the snapshot carries (items, batches, prices, rules).
import { sessionCryptoKey } from "../../../components/consult/draftStore.ts";
import type { LocalCopy } from "./posOffline.ts";

const DB = "nabd-pos-copy";
const STORE = "copy";

function open(): Promise<IDBDatabase | null> {
  return new Promise((resolve) => {
    try {
      if (typeof indexedDB === "undefined") return resolve(null);
      const req = indexedDB.open(DB, 1);
      req.onupgradeneeded = () => req.result.createObjectStore(STORE, { keyPath: "tenantId" });
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(null);
    } catch { resolve(null); }
  });
}

async function run<T>(mode: IDBTransactionMode, fn: (s: IDBObjectStore) => IDBRequest<T>): Promise<T | null> {
  const db = await open();
  if (!db) return null;
  return new Promise((resolve) => {
    try {
      const req = fn(db.transaction(STORE, mode).objectStore(STORE));
      req.onsuccess = () => { db.close(); resolve(req.result); };
      req.onerror = () => { db.close(); resolve(null); };
    } catch { db.close(); resolve(null); }
  });
}

/** The stored copy of this clinic, or null (none, other tab without the key, corrupt: the bad record is deleted). */
export async function readPosCopy(tenantId: string): Promise<LocalCopy | null> {
  const r = await run<{ tenantId: string; iv: BufferSource; ct: ArrayBuffer } | undefined>("readonly", (s) => s.get(tenantId));
  if (!r) return null;
  try {
    const copy = JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({ name: "AES-GCM", iv: r.iv }, await sessionCryptoKey(), r.ct))) as LocalCopy;
    if (copy.tenantId === tenantId) return copy;
  } catch { /* unreadable: dropped below */ }
  await run("readwrite", (s) => s.delete(tenantId));
  return null;
}

export async function writePosCopy(copy: LocalCopy): Promise<boolean> {
  try {
    const iv = crypto.getRandomValues(new Uint8Array(new ArrayBuffer(12)));
    const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await sessionCryptoKey(), new TextEncoder().encode(JSON.stringify(copy)));
    return (await run("readwrite", (s) => s.put({ tenantId: copy.tenantId, iv, ct }))) !== null;
  } catch { return false; }
}

/** Sign-out: delete the whole database. */
export function clearPosCopy(): Promise<void> {
  return new Promise((resolve) => {
    try {
      if (typeof indexedDB === "undefined") return resolve();
      const req = indexedDB.deleteDatabase(DB);
      req.onsuccess = req.onerror = req.onblocked = () => resolve();
    } catch { resolve(); }
  });
}
