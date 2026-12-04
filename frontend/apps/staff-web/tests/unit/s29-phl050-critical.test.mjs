// PHL-050 critical-value alerts: the countdown, who the banner is for, the form rules and the screens' wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labCritical.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const alert = (o = {}) => ({ id: "a1", status: "open", step: 1, orderingDoctorId: "d1", steps: [], calls: [], ackDeadline: "2026-11-24T10:15:00Z", ...o });

test("countdown counts down to the 15-minute deadline and then shows overdue", () => {
  const t0 = Date.parse("2026-11-24T10:00:00Z");
  assert.equal(m.countdown("2026-11-24T10:15:00Z", t0), "15:00");
  assert.equal(m.countdown("2026-11-24T10:15:00Z", t0 + 61_000), "13:59");
  assert.equal(m.countdown("2026-11-24T10:15:00Z", t0 + 15 * 60_000), "00:00");
  assert.equal(m.countdown("2026-11-24T10:15:00Z", t0 + 16 * 60_000 + 5_000), "overdue 01:05");
});

test("the banner is for the ordering doctor; an owner sees it once the duty-doctor step has run", () => {
  const a = [alert(), alert({ id: "a2", orderingDoctorId: "d2" }), alert({ id: "a3", orderingDoctorId: "d2", step: 3 }), alert({ id: "a4", status: "acknowledged" })];
  assert.deepEqual(m.forMe(a, "d1", false).map((x) => x.id), ["a1"]);
  assert.deepEqual(m.forMe(a, "o1", true).map((x) => x.id), ["a3"]);
  assert.deepEqual(m.forMe(a, null, false), []);
});

test("acknowledgement needs an action note and the call needs a name; bodies are trimmed", () => {
  assert.match(m.ackProblem("  "), /action/);
  assert.equal(m.ackProblem("gave calcium"), null);
  assert.match(m.callProblem(""), /name/);
  assert.deepEqual(m.ackBody(" ok "), { action: "ok" });
  assert.deepEqual(m.callBody(" Dr Rao ", "reached", true, " "), { calledName: "Dr Rao", outcome: "reached", readBack: true });
  assert.deepEqual(m.callBody("Dr Rao", "voicemail", false, "left msg"), { calledName: "Dr Rao", outcome: "voicemail", readBack: false, note: "left msg" });
  assert.match(m.refusal(409, "https://nabd/problems/already-acknowledged"), /Someone else/);
  assert.equal(m.refusal(500, "x"), null);
});

test("the call log is due only when every step has run; steps read in plain words", () => {
  const done = (o) => ({ step: 1, targetKind: "ordering_doctor", channel: "in_app", delayMinutes: 0, outcome: "done", at: "", ...o });
  assert.equal(m.callDue(alert({ steps: [done(), done({ step: 4, outcome: "pending" })] })), false);
  assert.equal(m.callDue(alert({ steps: [done(), done({ step: 4 })] })), true);
  assert.equal(m.callDue(alert({ status: "acknowledged", steps: [done()] })), false);
  assert.equal(m.stepLabel(done({ delayMinutes: 5, channel: "whatsapp" })), "5 min: Ordering doctor, WhatsApp/SMS");
  assert.match(m.stepLabel(done({ targetKind: "lab_manager" })), /phone and log the call/);
});

test("the banner is mounted in the shell and the call-log overlay on lab/validate", () => {
  assert.match(src("AppShell.tsx"), /<CriticalBanner \/>/);
  assert.match(src("components/lab/LabValidate.tsx"), /<LabCriticalCall \/>/);
  assert.match(src("CriticalBanner.tsx"), /role="alert"/);
  assert.match(src("components/lab/LabCriticalCall.tsx"), /data-testid="criticalcall"/);
  assert.match(src("CriticalBanner.tsx"), /\/lab\/critical-alerts\/\$\{a\.id\}\/acknowledge/);
  assert.match(src("components/lab/LabCriticalCall.tsx"), /\/lab\/critical-alerts\/\$\{a\.id\}\/calls/);
});
