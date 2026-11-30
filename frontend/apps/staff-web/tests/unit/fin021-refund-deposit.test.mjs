// FIN-021: refund-to-source chips and buttons, the deposit draft check and the patient wording. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const m = await import("../../app/lib/refundToSource.ts");

const read = (p) => readFileSync(new URL(p, import.meta.url), "utf8");
const src = (over = {}) => ({ paymentId: "p1", method: "upi", gateway: true, allocated: 400, refunded: 0, processing: 0, remaining: 400, attempts: [], ...over });

test("an approved gateway refund offers Refund to source and cash; none of it without billing:approve", () => {
  assert.deepEqual(m.sourceView(src(), true), { chip: "toRefund", failureReason: null, remaining: 400, toSource: true, cash: true });
  const viewer = m.sourceView(src(), false);
  assert.equal(viewer.toSource, false);
  assert.equal(viewer.cash, false);
  assert.equal(m.sourceView(src({ gateway: false, method: "cash" }), true).toSource, false); // cash payment: no gateway to send it to
});

test("processing until the webhook, refunded after it (acceptance 1)", () => {
  const p = m.sourceView(src({ processing: 400, remaining: 0, attempts: [{ gatewayRefundId: "g", amount: 400, status: "processing" }] }), true);
  assert.equal(p.chip, "processing");
  assert.equal(p.toSource, false);
  assert.equal(m.sourceView(src({ refunded: 400, remaining: 0, attempts: [{ gatewayRefundId: "g", amount: 400, status: "processed" }] }), true).chip, "refunded");
});

test("a failed refund shows the reason and the desk can retry or pay cash (acceptance 2)", () => {
  const f = m.sourceView(src({ attempts: [{ gatewayRefundId: "g", amount: 400, status: "failed", failureReason: "Beneficiary account closed" }] }), true);
  assert.equal(f.chip, "failed");
  assert.equal(f.failureReason, "Beneficiary account closed");
  assert.equal(f.toSource, true);
  assert.equal(f.cash, true);
});

test("the deposit draft: a number, above 0 when on, at most 1,000,000", () => {
  assert.equal(m.depositProblem(true, "200"), null);
  assert.equal(m.depositProblem(false, "0"), null);
  assert.match(m.depositProblem(true, "0"), /above 0/);
  assert.match(m.depositProblem(true, "abc"), /number/);
  assert.match(m.depositProblem(true, "2000000"), /at most/);
});

test("the patient wording names the amount and the cancellation window", () => {
  const w = m.depositWording("₹200.00", 24);
  assert.match(w, /₹200\.00/);
  assert.match(w, /24 hours before/);
  assert.match(m.depositWording("₹200.00", 1), /1 hour before/);
});

test("the screens gate the money actions on billing:approve and the deposit editor on the owner", () => {
  const refunds = read("../../app/components/billing/RefundsToSource.tsx");
  assert.match(refunds, /can\("billing:approve"\)/);
  assert.match(refunds, /intentKeys\(\)/);
  assert.match(refunds, /\/gateway-refund`/);
  const wf = read("../../app/components/workflows/OwnerWorkflows.tsx");
  assert.match(wf, /isOwner\(\)/);
  assert.match(wf, /\/setup\/policies\/booking_deposit/);
});
