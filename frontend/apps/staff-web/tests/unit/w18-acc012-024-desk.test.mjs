// W18 R-QUEUE-TAIL: the delay ladder (ACC-024) and the reserved walk-in marking on the doctor board (ACC-012).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { LATE_MINUTES } = await import("../../app/lib/doctorSession.ts");
const src = (p) => readFileSync(new URL(`../../app/components/arrivals/${p}`, import.meta.url), "utf8");
const en = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/arrivals.json", import.meta.url), "utf8"));

test("ACC-024: the doctor's ladder is 15, 30, 45 and 60 minutes", () => assert.deepEqual([...LATE_MINUTES], [15, 30, 45, 60]));
test("ACC-024: the desk form offers the same four steps (plus longer ones), told count and replies are shown after announcing", () => {
  const f = src("dialogs/DelayDialogs.tsx");
  assert.match(f, /DELAY_PRESETS = \[15, 30, 45, 60/);
  assert.match(f, /delay\.told/);
  assert.match(f, /onSeeReplies/);
});
test("ACC-024: the replies drawer reads the responses endpoint, with loading, empty and error states", () => {
  const f = src("dialogs/DelayReplies.tsx");
  assert.match(f, /delay\/\$\{delayId\}\/responses/);
  for (const s of ["Skeleton", "ErrorState", "EmptyState"]) assert.match(f, new RegExp(s));
});
test("ACC-024: every reply and status the server can send has a label", () => {
  const r = en.delay.replies;
  for (const k of ["ok", "reschedule", "cancel"]) assert.ok(r.reply[k], k);
  for (const k of ["queued", "sent", "delivered", "held", "skipped_no_consent", "failed"]) assert.ok(r.status[k], k);
});
test("ACC-012: a doctor column marks the times held for walk-ins only when there are some", () => {
  const f = src("doctors/DoctorBoard.tsx");
  assert.match(f, /reservedWalkInTimes && d\.reservedWalkInTimes\.length > 0/);
  assert.ok(en.doctorBoard.reserved.includes("{times}"));
});
