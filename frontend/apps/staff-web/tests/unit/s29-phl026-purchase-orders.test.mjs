// PHL-026 purchase-order screen rules. `node --test tests/unit/s29-phl026-purchase-orders.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";

const m = await import("../../app/lib/purchaseOrders.ts");
const all = () => true;
const only = (...p) => (x) => p.includes(x);

test("approve is absent for the creator, for users without pharmacy:approve, and for POs that need no approval", () => {
  const po = { status: "draft", requiresApproval: true, createdBy: "maker" };
  assert.equal(m.canApprove(po, "checker", all), true);
  assert.equal(m.canApprove(po, "maker", all), false);
  assert.equal(m.canApprove(po, "checker", only("pharmacy:purchase")), false);
  assert.equal(m.canApprove({ ...po, requiresApproval: false }, "checker", all), false);
  assert.equal(m.canApprove({ ...po, approvedBy: "checker" }, "other", all), false);
  assert.equal(m.canApprove(po, null, all), false);
});

test("send is offered only when it would not be refused: not while approval is pending, not once sent", () => {
  const pending = { status: "draft", requiresApproval: true };
  assert.equal(m.awaitsApproval(pending), true);
  assert.equal(m.canSend(pending, all), false);
  assert.equal(m.canSend({ ...pending, status: "approved", approvedBy: "x" }, all), true);
  assert.equal(m.canSend({ status: "draft", requiresApproval: false }, all), true);
  assert.equal(m.canSend({ status: "sent" }, all), false);
  assert.equal(m.canSend({ status: "draft" }, only("pharmacy:approve")), false);
});

test("cancel until goods arrive", () => {
  assert.equal(m.canCancel({ status: "sent", lines: [{ qty: 5, receivedQty: 0 }] }, all), true);
  assert.equal(m.canCancel({ status: "partially_received", lines: [{ qty: 5, receivedQty: 2 }] }, all), false);
  assert.equal(m.canCancel({ status: "cancelled" }, all), false);
  assert.equal(m.receivedText({ qty: 10, receivedQty: 4 }), "4 of 10");
});

test("draft needs a supplier, a picked item per line, whole quantities, no duplicates; blank rate is left out", () => {
  const rows = [{ itemId: "a", qty: "10", rate: "2.5" }, { itemId: "b", qty: "3", rate: "" }, m.EMPTY_ROW];
  assert.equal(m.draftProblem("s1", rows), null);
  assert.ok(m.draftProblem("", rows));
  assert.ok(m.draftProblem("s1", [m.EMPTY_ROW]));
  assert.ok(m.draftProblem("s1", [{ itemId: "", qty: "2", rate: "" }]));
  assert.ok(m.draftProblem("s1", [{ itemId: "a", qty: "1.5", rate: "" }]));
  assert.ok(m.draftProblem("s1", [{ itemId: "a", qty: "1", rate: "2.555" }]));
  assert.ok(m.draftProblem("s1", [{ itemId: "a", qty: "1", rate: "" }, { itemId: "a", qty: "2", rate: "" }]));
  assert.deepEqual(m.draftBody("s1", rows, "  rush "), {
    lines: [{ supplierId: "s1", itemId: "a", qty: 10, rate: 2.5 }, { supplierId: "s1", itemId: "b", qty: 3 }], note: "rush",
  });
  assert.equal("note" in m.draftBody("s1", rows, " "), false);
});

test("totals are summed in minor units without float drift", () => {
  assert.equal(m.totalMinor([{ qty: 3, rate: 0.1 }, { qty: 3, rate: 0.2 }]), 90);
  assert.equal(m.totalMinor([{ qty: "10", rate: "2.50" }, { qty: "2", rate: "" }, { qty: "", rate: "4" }]), 2500);
  assert.equal(m.poCurrency("IN"), "INR");
  assert.equal(m.poCurrency("SA"), "SAR");
});

test("threshold: empty means no approval; amounts have up to 2 decimals", () => {
  assert.deepEqual(m.parseThreshold(""), { ok: true, value: null });
  assert.deepEqual(m.parseThreshold("50000.50"), { ok: true, value: 50000.5 });
  assert.equal(m.parseThreshold("-1").ok, false);
  assert.equal(m.parseThreshold("1.234").ok, false);
});

test("send outcome names the channel; failures explain 422 no contact and 409 approval", () => {
  assert.match(m.sendOutcome({ sentChannel: "whatsapp" }), /WhatsApp/);
  assert.match(m.sendOutcome({ sentChannel: "email" }), /email/);
  assert.match(m.sendFailure(422, "x"), /no WhatsApp number or email/);
  assert.match(m.sendFailure(409, undefined), /approval/);
  assert.equal(m.sendFailure(500, "boom"), "boom");
  assert.equal(m.poStatusLabel("partially_received"), "Partly received");
});
