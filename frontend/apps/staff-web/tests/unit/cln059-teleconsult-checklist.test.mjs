// CLN-059: what keeps Start off until identity, consent and the device check are on the checklist. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";

const { EMPTY, missingStep, checksBody, minutes, running, ended } = await import("../../app/lib/teleChecklist.ts");

const full = { identityMethod: "photo_id", idType: "passport", consent: "explicit", recordingConsent: false, modality: "video", devicesChecked: true };

test("Start is off until every step is done, and names the first missing one", () => {
  assert.equal(missingStep(EMPTY, false), "identity");
  assert.equal(missingStep({ ...EMPTY, identityMethod: "photo_id" }, false), "idType");
  assert.equal(missingStep({ ...EMPTY, identityMethod: "known_patient" }, false), "consent");
  assert.equal(missingStep({ ...EMPTY, identityMethod: "known_patient", consent: "explicit" }, false), "modality");
  assert.equal(missingStep({ ...full, devicesChecked: false }, false), "devices");
  assert.equal(missingStep(full, false), null);
});

test("a first consult needs the ID type whatever the identity method", () => {
  const known = { ...full, identityMethod: "known_patient", idType: "" };
  assert.equal(missingStep(known, false), null);
  assert.equal(missingStep(known, true), "idType");
});

test("the request body carries the ID type only when one was typed", () => {
  assert.deepEqual(checksBody({ ...full, idType: " passport " }), { identityVerified: { method: "photo_id", idType: "passport" }, consent: "explicit", recordingConsent: false, modality: "video" });
  assert.deepEqual(checksBody({ ...full, identityMethod: "known_patient", idType: "" }).identityVerified, { method: "known_patient" });
});

test("call state and duration", () => {
  assert.equal(running({ startedAt: "2026-01-01T10:00:00Z", endedAt: null }), true);
  assert.equal(ended({ startedAt: "2026-01-01T10:00:00Z", endedAt: "2026-01-01T10:10:00Z" }), true);
  assert.equal(minutes(840), 14);
  assert.equal(minutes(20), 1);
  assert.equal(minutes(null), null);
});
