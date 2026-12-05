// FIN-019 AC4 / FIN-020: the pay panel is absent unless a gateway is connected and the invoice can take a payment; status reading is safe.
import { test } from "node:test";
import assert from "node:assert/strict";
const m = await import("../../app/components/checkout/payLinkModel.ts");

const ok = { connected: true, canEdit: true, invoiceStatus: "issued", balance: 400 };
test("FIN-019 AC4: no connected gateway or no billing:edit hides the pay panel (absent, not disabled)", () => {
  assert.equal(m.showPayPanel(ok), true);
  assert.equal(m.showPayPanel({ ...ok, connected: false }), false);
  assert.equal(m.showPayPanel({ ...ok, canEdit: false }), false);
});
test("a paid, void or zero-balance invoice has no pay panel", () => {
  for (const o of [{ invoiceStatus: "paid" }, { invoiceStatus: "void" }, { balance: 0 }]) assert.equal(m.showPayPanel({ ...ok, ...o }), false);
});
test("FIN-020: only paid, failed and expired end the wait; an unknown status never shows paid", () => {
  assert.deepEqual(["paid", "failed", "expired", "created", "weird", undefined].map(m.normaliseStatus), ["paid", "failed", "expired", "created", "created", "created"]);
  assert.equal(m.isFinal("created"), false);
  assert.equal(m.isFinal("paid"), true);
  assert.ok(m.POLL_MS <= 5000);
});
test("only a upi://pay deep link becomes a tap target", () => {
  assert.equal(m.upiHref("upi://pay?pa=clinic@bank&am=40000"), "upi://pay?pa=clinic@bank&am=40000");
  assert.equal(m.upiHref("javascript:alert(1)"), null);
  assert.equal(m.upiHref(undefined), null);
});
