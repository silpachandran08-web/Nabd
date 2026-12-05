// COM-043: the desk's confirmation chip. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { confirmationChip } from "../../app/(clinic)/schedule/confirmationChip.ts";

test("a patient's confirm reads 'Confirmed by patient'; nudged and flagged warn; none and arrived show nothing", () => {
  assert.deepEqual(confirmationChip("confirmed", "scheduled"), { label: "Confirmed by patient", tone: "ok" });
  assert.equal(confirmationChip("nudged", "scheduled").tone, "warn");
  assert.equal(confirmationChip("unconfirmed_flagged", "scheduled").label, "Unconfirmed");
  assert.equal(confirmationChip("none", "scheduled"), null);
  assert.equal(confirmationChip("confirmed", "waiting"), null);
  assert.equal(confirmationChip(undefined, "scheduled"), null);
});

// W7 R-ARRIVALS-UI: COM-006 calendar tick, ACC-011 token place, ACC-041 realtime refresh of the schedule
import { reminderTick, sessionTokenLabel } from "../../app/(clinic)/schedule/confirmationChip.ts";
import { resourcesFor } from "../../../../packages/api-client/sse/patch.ts";

test("COM-006: the reminder tick shows only on a booking that has not arrived, and none without a reminder", () => {
  assert.equal(reminderTick("read", "scheduled").tone, "blue");
  assert.equal(reminderTick("failed", "scheduled").glyph, "!");
  assert.equal(reminderTick("delivered", "scheduled").glyph, "✓✓");
  assert.equal(reminderTick(null, "scheduled"), null);
  assert.equal(reminderTick("read", "arrived"), null);
});

test("ACC-011: a token-session booking reads as a numbered place", () => {
  assert.equal(sessionTokenLabel("token", 7), "Token 7");
  assert.equal(sessionTokenLabel("slot", null), null);
  assert.equal(sessionTokenLabel("token", null), null);
});

test("ACC-041: the versioned confirmed event the server sends refreshes the schedule and queue, not only the requests inbox", () => {
  assert.deepEqual(resourcesFor("scheduling.appointment.confirmed.v1"), ["booking-requests", "schedule", "queue"]);
  assert.deepEqual(resourcesFor("scheduling.appointment.booked.v1"), ["booking-requests"]);
});
