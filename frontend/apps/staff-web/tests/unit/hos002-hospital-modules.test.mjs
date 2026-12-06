// HOS-002: nav filtering by hospital module mode, the options offered and the refusal messages.
import { test } from "node:test";
import assert from "node:assert/strict";
const { hospitalNavAllowed, modeOptions, changeErrorMessage } = await import("../../app/lib/hospitalModules.ts");

const item = (module, mode, entitled = true) => ({ module, mode, entitled, version: 1 });
const modes = [item("er", "off"), item("radiology", "partner"), item("ipd", "native"), item("ot", "off", false)];

test("an off module hides its screens and nothing else", () => {
  assert.equal(hospitalNavAllowed("/emergency", modes), false);
  assert.equal(hospitalNavAllowed("/er/triage", modes), false);
  assert.equal(hospitalNavAllowed("/ot", modes), false);
  assert.equal(hospitalNavAllowed("/radiology/worklist", modes), true, "partner mode still shows the screens");
  assert.equal(hospitalNavAllowed("/ward?tab=beds", modes), true);
  assert.equal(hospitalNavAllowed("/patients", modes), true, "a clinic route is never touched");
  assert.equal(hospitalNavAllowed("/erx", modes), true, "prefix match is per path segment");
});

test("unknown modes never hide an item", () => {
  assert.equal(hospitalNavAllowed("/emergency", null), true);
  assert.equal(hospitalNavAllowed("/cssd", modes), true);
});

test("native is not offered when the plan lacks the module", () => {
  assert.deepEqual(modeOptions(item("ot", "off", false)), ["off", "partner"]);
  assert.deepEqual(modeOptions(item("ipd", "off")), ["off", "native", "partner"]);
});

test("server refusals map to plain messages", () => {
  assert.match(changeErrorMessage(403, "MODULE_NOT_ENTITLED"), /plan/);
  assert.match(changeErrorMessage(409, "OPEN_RECORDS", 3), /3 open/);
  assert.match(changeErrorMessage(422, "PARTNER_CONNECTION_REQUIRED"), /partner/);
  assert.equal(changeErrorMessage(500, undefined), "The change could not be saved.");
});
