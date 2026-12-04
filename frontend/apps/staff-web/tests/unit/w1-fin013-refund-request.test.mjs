// FIN-013 refund drawer rules and FIN-006.4 series rules. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";

const r = await import("../../app/components/checkout/refundRequest.ts");
const s = await import("../../app/components/setup/invoiceSeries.ts");

const inv = { id: "i1", invoiceNumber: "INV-1", currency: "INR", status: "paid", total: 100, paid: 100,
  lineItems: [{ id: "l1", chargeName: "Scaling", quantity: 2, lineTotal: 100 }], payments: [{ id: "p1", method: "cash", amount: 60 }, { id: "p2", method: "upi", amount: 40 }] };
const form = (o = {}) => ({ basis: "lines", picks: {}, amount: "", reasonCode: "goodwill", note: "", needsNote: false, paymentId: "", ...o });

test("a refund needs a reason, a ticked line with a valid quantity, and a note when the reason asks", () => {
  assert.equal(r.refundBody(inv, form({ reasonCode: "" })).problem, "reasonRequired");
  assert.equal(r.refundBody(inv, form()).problem, "pickLine");
  assert.equal(r.refundBody(inv, form({ picks: { l1: "3" } })).problem, "qtyRange");
  assert.equal(r.refundBody(inv, form({ picks: { l1: "1" }, needsNote: true })).problem, "noteRequired");
  assert.deepEqual(r.refundBody(inv, form({ picks: { l1: "2" } })).body, { reasonCode: "goodwill", lines: [{ lineId: "l1", quantity: 2 }] });
});

test("an amount refund can name one payment, never more than it holds", () => {
  const f = form({ basis: "amount", amount: "30" });
  assert.deepEqual(r.refundBody(inv, f).body, { reasonCode: "goodwill", amount: 30 });
  assert.deepEqual(r.refundBody(inv, { ...f, paymentId: "p2" }).body.refundTo, [{ paymentId: "p2", amount: 30 }]);
  assert.equal(r.refundBody(inv, { ...f, amount: "50", paymentId: "p2" }).problem, "paymentRoom");
  assert.equal(r.refundBody(inv, { ...f, amount: "0" }).problem, "amountInvalid");
});

test("refundable only with money taken and not void or refunded; server codes map to messages", () => {
  assert.equal(r.refundable({ status: "paid", paid: 5 }), true);
  assert.equal(r.refundable({ status: "refunded", paid: 5 }), false);
  assert.equal(r.refundable({ status: "unpaid", paid: 0 }), false);
  assert.equal(r.refundErrorKey({ code: "SAME_USER" }), "sameUser");
  assert.equal(r.refundErrorKey({ code: "OTHER" }), null);
});

test("series patterns: valid shapes, preview, error codes", () => {
  assert.equal(s.validPattern("SKN/{FY}/"), true);
  assert.equal(s.validPattern("bad pattern"), false);
  assert.equal(s.validPattern(""), false);
  assert.equal(s.preview("SKN/{FY}/", { fiscalYear: "25-26", nextNumber: 7, pad: 5 }), "SKN/25-26/00007");
  assert.equal(s.seriesErrorKey({ code: "SERIES_IN_USE" }), "inUse");
  assert.equal(s.seriesErrorKey(undefined), null);
});
