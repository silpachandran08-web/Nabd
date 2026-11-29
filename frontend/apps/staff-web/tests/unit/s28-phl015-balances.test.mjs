// PHL-015: remaining qty on the worklist, and the "balances waiting" banner rules. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { lineText, qtyLeft } from "../../app/components/setup/worklistLogic.ts";
import { addResults, chunks, entryIds, NOTIFY_CHUNK } from "../../app/components/setup/balanceLogic.ts";

test("AC1: 30 prescribed, 10 given -> 20 left; the server's qtyRemaining (refills counted) wins", () => {
  assert.equal(qtyLeft({ qtyPrescribed: 30, qtyDispensed: 10 }), 20);
  assert.equal(qtyLeft({ qtyPrescribed: 30, qtyDispensed: 30, qtyRemaining: 60 }), 60);
  assert.equal(qtyLeft({ qtyPrescribed: 30, qtyDispensed: 40 }), 0);
  assert.equal(lineText({ drug: "X", qtyPrescribed: 30, qtyDispensed: 10, qtyRemaining: 20 }), "X × 30 (10 given, 20 left)");
});

test("AC4: entry ids are de-duplicated across the received items and sent in chunks the server accepts", () => {
  const page = (...ids) => ({ items: ids.map((id) => ({ entry: { id } })), nextCursor: null });
  assert.deepEqual(entryIds([page("a", "b"), page("b", "c")]), ["a", "b", "c"]);
  const ids = Array.from({ length: NOTIFY_CHUNK * 2 + 1 }, (_, i) => `e${i}`);
  assert.deepEqual(chunks(ids).map((c) => c.length), [NOTIFY_CHUNK, NOTIFY_CHUNK, 1]);
  assert.deepEqual(chunks([]), []);
  assert.deepEqual(addResults([{ accepted: 1, skipped: 1 }, { accepted: 2, skipped: 0 }]), { accepted: 3, skipped: 1 });
});
