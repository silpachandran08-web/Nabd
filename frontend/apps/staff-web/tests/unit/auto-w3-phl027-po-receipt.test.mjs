// PHL-027 receive-grid rules. `node --test tests/unit/auto-w3-phl027-po-receipt.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";

const m = await import("../../app/lib/poReceipt.ts");
const po = { status: "sent", lines: [{ id: "l1", itemName: "A", qty: 10, receivedQty: 0, rate: 20 }, { id: "l2", itemName: "B", qty: 5, receivedQty: 5, rate: 3.5 }, { id: "l3", itemName: "C", qty: 8, receivedQty: 3, rate: 1.1 }] };
const today = "2026-12-04";

test("receive is offered only for sent or partly received POs with an open line, to purchasers", () => {
  assert.equal(m.canReceive(po, () => true), true);
  assert.equal(m.canReceive(po, () => false), false);
  assert.equal(m.canReceive({ ...po, status: "draft" }, () => true), false);
  assert.equal(m.canReceive({ status: "sent", lines: [{ id: "x", qty: 2, receivedQty: 2 }] }, () => true), false);
});

test("rows are pre-filled from the open PO lines: open quantity, PO rate", () => {
  const rows = m.receiveRows(po);
  assert.deepEqual(rows.map((r) => [r.poLineId, r.qty, r.rate]), [["l1", "10", "20.00"], ["l3", "5", "1.10"]]);
});

test("rate above the PO rate warns; the percent is exact in minor units", () => {
  assert.equal(m.rateWarning({ rate: "21.00", poRate: 20 }), true);
  assert.equal(m.rateWarning({ rate: "20.00", poRate: 20 }), false);
  assert.equal(m.rateWarning({ rate: "19.00", poRate: 20 }), false);
  assert.equal(m.variancePct({ rate: "21.00", poRate: 20 }), 5);
  assert.equal(m.variancePct({ rate: "1.00", poRate: 0 }), null);
});

test("posting is blocked until bill, batch, expiry (not expired), MRP and quantities are right", () => {
  const rows = m.receiveRows(po).map((r) => ({ ...r, batchNo: "B1", expiryDate: "2028-01-31", mrp: "30" }));
  assert.equal(m.receiveProblem("INV-1", "2026-12-04", rows, today), null);
  assert.ok(m.receiveProblem("", "2026-12-04", rows, today));
  assert.ok(m.receiveProblem("INV-1", "2026-12-04", [{ ...rows[0], batchNo: "" }, rows[1]], today));
  assert.match(m.receiveProblem("INV-1", "2026-12-04", [{ ...rows[0], expiryDate: "2026-12-03" }, rows[1]], today), /expired/);
  assert.match(m.receiveProblem("INV-1", "2026-12-04", [{ ...rows[0], damagedQty: "11" }, rows[1]], today), /damaged/);
  assert.match(m.receiveProblem("INV-1", "2026-12-04", [{ ...rows[0], qty: "11" }, rows[1]], today), /ordered/);
  assert.match(m.receiveProblem("INV-1", "2026-12-04", rows.map((r) => ({ ...r, qty: "0" })), today), /Nothing to receive/);
  // a short line left at 0 is simply not part of the delivery and needs no batch
  assert.equal(m.receiveProblem("INV-1", "2026-12-04", [rows[0], { ...rows[1], qty: "0", batchNo: "" }], today), null);
});

test("the body carries received lines only, optional free and damaged left out when blank", () => {
  const rows = m.receiveRows(po).map((r) => ({ ...r, batchNo: " B1 ", expiryDate: "2028-01-31", mrp: "30" }));
  rows[0].damagedQty = "2"; rows[1].qty = "0";
  assert.deepEqual(m.receiveBody(" INV-1 ", "2026-12-04", rows), {
    billNumber: "INV-1", billDate: "2026-12-04", lines: [{ poLineId: "l1", batchNo: "B1", expiryDate: "2028-01-31", mrp: 30, rate: 20, qty: 10, damagedQty: 2 }],
  });
});

test("failures and outcome are plain language", () => {
  assert.match(m.receiveFailure("https://x/problems/duplicate-supplier-bill", undefined), /already posted/);
  assert.match(m.receiveFailure("x/batch-expired", "Line 2 has an expiry date in the past"), /Line 2/);
  assert.match(m.receiveOutcome({ poStatus: "partially_received", balancesWaiting: 2, lines: [{ damagedQty: 2, rateWarning: true }] }), /2 damaged units.*1 line above.*2 patients are waiting/);
  assert.match(m.receiveOutcome({ poStatus: "received" }), /fully received/);
});
