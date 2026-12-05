// ACC-034: the offline outbox in IndexedDB, one record per clinic, AES-GCM sealed with the per-session key (draftStore's sessionCryptoKey):
// the record is unreadable without the staff session, and sign-out deletes the whole database (idleLock.clearLocalSessionData).
// Every call swallows storage errors: no storage or no WebCrypto means no offline desk, never a plaintext copy.
import { sessionCryptoKey } from "../../../components/consult/draftStore.ts";
import type { Outbox } from "./offlineLogic.ts";

const DB = "nabd-offline-desk";
const STORE = "outbox";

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

/** "none": nothing stored; "unreadable": a record exists but this tab has no key (kept, so the person sees it, never deleted here). */
export async function readOutbox(tenantId: string): Promise<{ state: "ok"; box: Outbox } | { state: "none" } | { state: "unreadable" }> {
  const r = await run<{ tenantId: string; iv: BufferSource; ct: ArrayBuffer } | undefined>("readonly", (s) => s.get(tenantId));
  if (!r) return { state: "none" };
  try {
    const box = JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({ name: "AES-GCM", iv: r.iv }, await sessionCryptoKey(), r.ct))) as Outbox;
    if (box.tenantId === tenantId) return { state: "ok", box };
  } catch { /* wrong key */ }
  return { state: "unreadable" };
}

export async function writeOutbox(box: Outbox): Promise<boolean> {
  try {
    const iv = crypto.getRandomValues(new Uint8Array(new ArrayBuffer(12)));
    const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await sessionCryptoKey(), new TextEncoder().encode(JSON.stringify(box)));
    return (await run("readwrite", (s) => s.put({ tenantId: box.tenantId, iv, ct }))) !== null;
  } catch {
    return false;
  }
}

/** Sign-out: delete the whole database. */
export function clearOutbox(): Promise<void> {
  return new Promise((resolve) => {
    try {
      if (typeof indexedDB === "undefined") return resolve();
      const req = indexedDB.deleteDatabase(DB);
      req.onsuccess = req.onerror = req.onblocked = () => resolve();
    } catch { resolve(); }
  });
}
