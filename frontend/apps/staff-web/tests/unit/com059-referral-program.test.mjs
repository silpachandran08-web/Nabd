// COM-059: the referral settings form checks the reward, the credit amount, the ranges and the KSA permit before the server does; no cash type exists.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const m = await import("../../app/components/growth/referralProgram.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");

const s = { minorUnits: 2, advertisingPermitRequired: false, advertisingPermitAcknowledgedAt: null };
const ok = { enabled: true, type: "wallet_credit", amount: "200", addon: "", cap: "5", expiry: "90", permit: false };

test("the reward types are clinic credit only: there is no cash entry", () => {
  assert.deepEqual([...m.REWARD_TYPES], ["discount", "addon", "wallet_credit"]);
  assert.ok(![...m.REWARD_TYPES].some((x) => /cash|payout|transfer/i.test(x)));
  assert.ok(!/cash|payout/i.test(src("components/growth/ReferralRewardsPanel.tsx").replace(/\/\/.*$/gm, "")), "the panel offers no cash wording");
});

test("amounts are typed in major units and sent in minor units", () => {
  assert.equal(m.toMinor("200", 2), 20000);
  assert.equal(m.toMinor("12.50", 2), 1250);
  assert.equal(m.toMinor("0", 2), null);
  assert.equal(m.toMinor("-1", 2), null);
  assert.equal(m.toMinor("abc", 2), null);
  assert.equal(m.toMinor("5", 3), 5000);
  assert.equal(m.toMajor(20000, 2), "200.00");
});

test("a programme that is on needs its reward value; one that is off needs only valid ranges", () => {
  assert.equal(m.draftProblem(ok, s), null);
  assert.equal(m.draftProblem({ ...ok, type: "" }, s), "type");
  assert.equal(m.draftProblem({ ...ok, enabled: false, type: "", amount: "" }, s), null);
  assert.equal(m.draftProblem({ ...ok, amount: "" }, s), "amount");
  assert.equal(m.draftProblem({ ...ok, type: "addon" }, s), "addon");
  assert.equal(m.draftProblem({ ...ok, type: "addon", addon: "SCALE" }, s), null);
  assert.equal(m.draftProblem({ ...ok, cap: "0" }, s), "cap");
  assert.equal(m.draftProblem({ ...ok, cap: "51" }, s), "cap");
  assert.equal(m.draftProblem({ ...ok, expiry: "366" }, s), "expiry");
});

test("a KSA clinic must confirm the advertising permit once before turning the programme on", () => {
  const ksa = { ...s, advertisingPermitRequired: true };
  assert.equal(m.draftProblem(ok, ksa), "permit");
  assert.equal(m.draftProblem({ ...ok, permit: true }, ksa), null);
  assert.equal(m.draftProblem(ok, { ...ksa, advertisingPermitAcknowledgedAt: "2026-12-01T10:00:00Z" }), null);
  assert.equal(m.draftProblem({ ...ok, enabled: false, permit: false }, ksa), null);
  assert.equal(m.toRequest({ ...ok, permit: true }, ksa).advertisingPermitAcknowledged, true);
  assert.equal("advertisingPermitAcknowledged" in m.toRequest(ok, s), false);
});

test("the request carries the minor-unit credit or the add-on code, never both", () => {
  assert.deepEqual(m.toRequest(ok, s), { enabled: true, rewardType: "wallet_credit", amountMinor: 20000, addonChargeCode: null, monthlyCap: 5, expiryDays: 90 });
  const a = m.toRequest({ ...ok, type: "addon", addon: " SCALE ", amount: "99" }, s);
  assert.equal(a.amountMinor, null);
  assert.equal(a.addonChargeCode, "SCALE");
});

test("a capped row says 'Monthly cap reached'", () => {
  assert.equal(m.rowStatusKey({ status: "capped", reason: "MONTHLY_CAP_REACHED" }), "monthlyCapReached");
  assert.equal(m.rowStatusKey({ status: "rewarded", reason: null }), "rewarded");
  const en = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/shell.json", import.meta.url), "utf8"));
  assert.equal(en.referral.status.monthlyCapReached, "Monthly cap reached");
});

test("the growth page shows the referral tab only with setup:view", () => {
  const page = src("(clinic)/growth/page.tsx");
  assert.match(page, /\{rules && <ReferralRewardsPanel \/>\}/);
  assert.match(src("components/growth/ReferralRewardsPanel.tsx"), /canEdit = can\("setup:edit"\)/);
});
