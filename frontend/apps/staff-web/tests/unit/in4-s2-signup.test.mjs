import test from "node:test";
import assert from "node:assert/strict";
import { initialSignup, signupReducer, normalizeMobile, mobileValid, otpValid, formErrors, stageOf, starterSpecialtyFor, showDemoWatermark } from "../../app/lib/signup.ts";
import { readFileSync } from "node:fs";

test("mobile: ten Indian digits get +91, international kept, junk refused", () => {
  assert.equal(normalizeMobile("98765 43210"), "+919876543210");
  assert.equal(normalizeMobile("+971 50 123 4567"), "+971501234567");
  assert.equal(mobileValid("98765 43210"), true);
  assert.equal(mobileValid("12345"), false);
  assert.equal(mobileValid("abc"), false);
  assert.equal(otpValid("123456"), true);
  assert.equal(otpValid("12345"), false);
});

test("form errors list every blocking field; captcha only when configured", () => {
  const ok = { edition: "clinic", clinicName: "Skin Care", specialty: "dermatology", mobile: "9876543210", consent: true };
  assert.deepEqual(formErrors(ok, false, ""), {});
  assert.deepEqual(formErrors(ok, true, ""), { captcha: true });
  assert.deepEqual(Object.keys(formErrors({ edition: "", clinicName: " ", specialty: "", mobile: "1", consent: false }, false, "")).sort(), ["clinicName", "consent", "edition", "mobile", "specialty"]);
});

test("reducer walks details -> otp -> launching -> failed -> reset", () => {
  let s = signupReducer(initialSignup, { type: "busy" });
  assert.equal(s.busy, true);
  s = signupReducer(s, { type: "otpSent", signupId: "abc", channel: "whatsapp" });
  assert.deepEqual([s.view, s.signupId, s.busy], ["otp", "abc", false]);
  s = signupReducer(s, { type: "error", message: "wrong", retryAfter: 30 });
  assert.deepEqual([s.view, s.error, s.retryAfter], ["otp", "wrong", 30]);
  s = signupReducer(s, { type: "verified" });
  assert.equal(s.view, "launching");
  s = signupReducer(s, { type: "failed", message: "x" });
  assert.equal(s.view, "failed");
  assert.deepEqual(signupReducer(s, { type: "reset" }), initialSignup);
});

test("status stages", () => {
  assert.equal(stageOf(null), "queued");
  assert.equal(stageOf({ status: "provisioning" }), "provisioning");
  assert.equal(stageOf({ status: "ready" }), "ready");
  assert.equal(stageOf({ status: "failed" }), "failed");
});

test("ADM-007: dermatology maps to the derma starter list, unknown to nothing", () => {
  assert.equal(starterSpecialtyFor("dermatology"), "derma");
  assert.equal(starterSpecialtyFor("general_practice"), "gp");
  assert.equal(starterSpecialtyFor("paediatrics"), "paediatric");
  assert.equal(starterSpecialtyFor("astrology"), null);
  assert.equal(starterSpecialtyFor(null), null);
});

test("watermark shows only while trialing", () => {
  assert.equal(showDemoWatermark(null), false);
  assert.equal(showDemoWatermark({ tenantStatus: "active" }), false);
  assert.equal(showDemoWatermark({ tenantStatus: "trialing" }), true);
});

test("watermark is non-dismissable and signup/hi keys match en", () => {
  const src = readFileSync(new URL("../../app/components/setup/DemoWatermark.tsx", import.meta.url), "utf8");
  assert.ok(!/onClick|button|Escape|addEventListener/.test(src));
  const m = (loc, ns) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${loc}/${ns}.json`, import.meta.url), "utf8"));
  const keys = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (v && typeof v === "object" ? keys(v, `${p}${k}.`) : [`${p}${k}`]));
  assert.deepEqual(keys(m("hi", "login").signup).sort(), keys(m("en", "login").signup).sort());
  assert.ok(m("hi", "shell").demoWatermark && m("hi", "shell").pages.signup);
});
