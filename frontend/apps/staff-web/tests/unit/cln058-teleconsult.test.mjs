// CLN-058: the pure rules behind the video-consultation owner card and the doctor's video list.
import { test } from "node:test";
import assert from "node:assert/strict";
const { doctorProblem, toRequest, toForm, switchProblem, isVideo, videoState, videoVisits } = await import("../../app/lib/teleconsult.ts");

test("a disabled doctor needs no fee; an enabled one needs a fee code and 5-120 minutes", () => {
  assert.equal(doctorProblem({ enabled: false, feeChargeCode: "", slotMinutes: "" }), null);
  assert.equal(doctorProblem({ enabled: true, feeChargeCode: "", slotMinutes: "20" }), "fee");
  assert.equal(doctorProblem({ enabled: true, feeChargeCode: "TELE", slotMinutes: "4" }), "minutes");
  assert.equal(doctorProblem({ enabled: true, feeChargeCode: "TELE", slotMinutes: "121" }), "minutes");
  assert.equal(doctorProblem({ enabled: true, feeChargeCode: "TELE", slotMinutes: "20.5" }), "minutes");
  assert.equal(doctorProblem({ enabled: true, feeChargeCode: "TELE", slotMinutes: "20" }), null);
});

test("the request keeps null for what was not set and a number for the duration", () => {
  assert.deepEqual(toRequest({ enabled: true, feeChargeCode: " TELE ", slotMinutes: "20" }), { enabled: true, feeChargeCode: "TELE", slotMinutes: 20 });
  assert.deepEqual(toRequest({ enabled: false, feeChargeCode: "", slotMinutes: "" }), { enabled: false, feeChargeCode: null, slotMinutes: null });
  assert.deepEqual(toForm({ doctorId: "d", name: "Dr", enabled: true, feeChargeCode: "TELE", feeAmount: 400, slotMinutes: 20 }), { enabled: true, feeChargeCode: "TELE", slotMinutes: "20" });
});

test("switching on needs the acknowledgement, switching off does not", () => {
  assert.equal(switchProblem(true, false), "ack");
  assert.equal(switchProblem(true, true), null);
  assert.equal(switchProblem(false, false), null);
});

test("a video visit is told from an appointment or a queue entry; a held one awaits payment", () => {
  assert.equal(isVideo({ visitClass: "teleconsult" }), true);
  assert.equal(isVideo({ encounterClass: "teleconsult" }), true);
  assert.equal(isVideo({ visitClass: "ambulatory", encounterClass: "ambulatory" }), false);
  assert.equal(isVideo({}), false);
  assert.equal(videoState({ visitClass: "teleconsult", holdExpiresAt: "2030-01-01T10:15:00Z" }), "awaitingPayment");
  assert.equal(videoState({ visitClass: "teleconsult", holdExpiresAt: null }), "booked");
});

test("today's video list is earliest first and leaves out cancelled and ordinary visits", () => {
  const list = [
    { id: 1, startTime: "2030-01-01T11:00:00Z", status: "scheduled", visitClass: "teleconsult" },
    { id: 2, startTime: "2030-01-01T09:00:00Z", status: "scheduled", visitClass: "ambulatory" },
    { id: 3, startTime: "2030-01-01T10:00:00Z", status: "scheduled", visitClass: "teleconsult" },
    { id: 4, startTime: "2030-01-01T10:30:00Z", status: "cancelled", visitClass: "teleconsult" },
  ];
  assert.deepEqual(videoVisits(list).map((a) => a.id), [3, 1]);
});
