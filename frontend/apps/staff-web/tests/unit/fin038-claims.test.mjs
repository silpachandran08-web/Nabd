// FIN-038: the claims board's pure rules.
import { test } from "node:test";
import assert from "node:assert/strict";
const m = await import("../../app/(clinic)/billing/claims/claimsModel.ts");

test("minor units use the currency's exponent", () => {
  assert.equal(m.toMinor("750", "INR"), 75000);
  assert.equal(m.toMinor("750.5", "INR"), 75050);
  assert.equal(m.toMinor("750.505", "INR"), null);
  assert.equal(m.toMinor("-1", "INR"), null);
  assert.equal(m.toMinor("12", "JPY"), 12);
  assert.equal(m.toMinor("1.5", "JPY"), null);
  assert.equal(m.toMinor("1.234", "KWD"), 1234);
  assert.match(m.formatMinor(80000, "INR"), /800\.00/);
});

const f = (o = {}) => ({ ref: "RA-1", paid: "615", deduction: "25", reasonCode: "CO_PAY_CAP", reason: "Room rent cap", ...o });

test("a short-pay becomes one payment and one deduction with its reason", () => {
  const r = m.buildSettlement(f(), "INR", 64000);
  assert.deepEqual(r.body, { settlementRef: "RA-1", paidMinor: 61500, deductions: [{ amountMinor: 2500, reasonCode: "CO_PAY_CAP", reason: "Room rent cap" }] });
});

test("each problem is named before anything is sent", () => {
  assert.equal(m.buildSettlement(f({ ref: " " }), "INR", 1e9).problem, "ref");
  assert.equal(m.buildSettlement(f({ paid: "abc" }), "INR", 1e9).problem, "amount");
  assert.equal(m.buildSettlement(f({ paid: "", deduction: "" }), "INR", 1e9).problem, "empty");
  assert.equal(m.buildSettlement(f({ reasonCode: "" }), "INR", 1e9).problem, "reasonCode");
  assert.equal(m.buildSettlement(f(), "INR", 63999).problem, "exceeds");
  assert.equal(m.buildSettlement(f({ deduction: "", reasonCode: "" }), "INR", 61500).body.deductions.length, 0);
});

test("statuses decide which actions the panel offers", () => {
  assert.ok(m.isOpen("approved") && m.isOpen("partially_paid"));
  assert.ok(!m.isOpen("settled") && !m.isOpen("rejected") && !m.isOpen("scrub_failed"));
  assert.ok(m.canResend("scrub_failed") && !m.canResend("submitted"));
  assert.equal(m.leftOf({ claimedMinor: 100, paidMinor: 30, deductedMinor: 20 }), 50);
  assert.equal(m.pendingDeductions([{ decision: "pending" }, { decision: "write_off" }]).length, 1);
});

test("the board query carries the status filter and the cursor", () => {
  assert.equal(m.nextPageQuery("", null), "");
  assert.equal(m.nextPageQuery("settled", "123_abc"), "?status=settled&cursor=123_abc");
});
