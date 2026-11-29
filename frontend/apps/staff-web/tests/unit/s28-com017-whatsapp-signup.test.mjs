// COM-017: the "Your own WhatsApp number" card: Meta popup messages, the disabled-with-upgrade state, the stepper and the error mapping.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { SIGNUP_TARGET, parseSignupMessage, connectState, ownSender, stepIndex, isSettling, canConnect, signupErrorKey } = await import("../../app/lib/whatsappSignup.ts");

const own = (status) => ({ id: "s1", kind: "TENANT", displayPhone: "+91 40000 12345", displayName: "Clinic", status, qualityRating: null, tier: null, templatesSubmitted: 1, templatesTotal: 3 });
const base = { entitled: true, upgradePlan: null, signupAvailable: true, metaAppId: "1", metaConfigId: "2", sharedFallback: true, senders: [] };

test("the step-up is bound to the signup target", () => {
  assert.equal(SIGNUP_TARGET, "whatsapp-signup");
});

test("only a facebook.com popup that finished with both ids is accepted; closing it is a cancel", () => {
  const ok = JSON.stringify({ type: "WA_EMBEDDED_SIGNUP", event: "FINISH", data: { phone_number_id: "109876543210", waba_id: "209876543210" } });
  assert.deepEqual(parseSignupMessage("https://www.facebook.com", ok), { phoneNumberId: "109876543210", wabaId: "209876543210" });
  assert.deepEqual(parseSignupMessage("https://web.facebook.com", JSON.parse(ok)), { phoneNumberId: "109876543210", wabaId: "209876543210" });
  assert.deepEqual(parseSignupMessage("https://www.facebook.com", JSON.stringify({ type: "WA_EMBEDDED_SIGNUP", event: "CANCEL", data: {} })), { cancelled: true });
  assert.equal(parseSignupMessage("https://evil.example.com", ok), null, "another origin");
  assert.equal(parseSignupMessage("https://facebook.com.evil.example", ok), null, "a look-alike origin");
  assert.equal(parseSignupMessage("https://www.facebook.com", "not json"), null);
  assert.equal(parseSignupMessage("https://www.facebook.com", JSON.stringify({ type: "OTHER", event: "FINISH" })), null);
  assert.equal(parseSignupMessage("https://www.facebook.com", JSON.stringify({ type: "WA_EMBEDDED_SIGNUP", event: "FINISH", data: { phone_number_id: "x", waba_id: "1" } })), null, "ids must be digits");
});

test("without the entitlement the button stays, disabled, with the upgrade path (the AC5 exception)", () => {
  assert.equal(connectState(null), "loading");
  assert.equal(connectState({ ...base, entitled: false, upgradePlan: "Growth", signupAvailable: false }), "upgrade");
  assert.equal(connectState({ ...base, signupAvailable: false }), "unavailable");
  assert.equal(connectState(base), "ready");
  assert.equal(connectState({ ...base, senders: [own("verifying")] }), "connected");
  assert.equal(connectState({ ...base, senders: [own("disabled")] }), "ready", "a disabled number can be replaced");
  const src = readFileSync(new URL("../../app/components/integrations/WhatsAppConnect.tsx", import.meta.url), "utf8");
  assert.match(src, /state === "upgrade"[\s\S]*?disabled aria-disabled="true"[\s\S]*?href="\/plan"/, "the upgrade state renders a disabled button and links to the plan page");
});

test("the stepper follows the sender status and polling stops once it is active", () => {
  assert.equal(stepIndex("pending"), 1);
  assert.equal(stepIndex("verifying"), 1);
  assert.equal(stepIndex("active"), 2);
  assert.equal(stepIndex("restricted"), -1);
  assert.equal(isSettling(own("verifying")), true);
  assert.equal(isSettling(own("active")), false);
  assert.equal(isSettling(null), false);
  assert.equal(ownSender({ ...base, senders: [{ ...own("active"), kind: "SHARED" }] }), null, "the shared number is not the clinic's own");
});

test("the connect button needs the six-digit authenticator code", () => {
  assert.equal(canConnect("12345"), false);
  assert.equal(canConnect("123456"), true);
});

test("each gateway refusal gets its own plain message key", () => {
  const e = (status, type, title) => ({ status, title, problem: { type } });
  assert.equal(signupErrorKey(new Error("offline")), "network");
  assert.equal(signupErrorKey(e(403, "https://nabd/errors/not-entitled", "NOT_ENTITLED")), "notEntitled");
  assert.equal(signupErrorKey(e(409, "https://nabd/errors/sender-exists", "SENDER_EXISTS")), "exists");
  assert.equal(signupErrorKey(e(422, "https://nabd/errors/meta-code-invalid", "META_CODE_INVALID")), "codeInvalid");
  assert.equal(signupErrorKey(e(403, "https://nabd/errors/step-up-required", "x")), "stepUp");
  assert.equal(signupErrorKey(e(403, "about:blank", "Forbidden")), "notOwner");
  assert.equal(signupErrorKey(e(503, "https://nabd/errors/messaging-unavailable", "x")), "unavailable");
  assert.equal(signupErrorKey(e(500, "about:blank", "x")), "generic");
});

test("the card never keeps Meta's code: it is a local in the connect handler, not state, storage or a log", () => {
  const src = readFileSync(new URL("../../app/components/integrations/WhatsAppConnect.tsx", import.meta.url), "utf8");
  assert.doesNotMatch(src, /localStorage|sessionStorage|console\./);
  assert.doesNotMatch(src, /useState<[^>]*metaCode|setMetaCode/);
});
