// PHL-049: the doctor's lab inbox rules and the owner's lab nav item. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { sortInbox, patientState, canRelease } from "../../app/lib/labReports.ts";

const r = (o) => ({ id: "x", orderId: "o", patientId: "p", patientName: "A", version: 1, updated: false, status: "released", sensitive: false, critical: false, createdAt: "2026-01-01T00:00:00Z", acknowledged: true, ...o });

test("critical first, then unseen, then newest", () => {
  const out = sortInbox([r({ id: "old", createdAt: "2026-01-01T00:00:00Z" }), r({ id: "new", createdAt: "2026-02-01T00:00:00Z" }), r({ id: "unseen", acknowledged: false }), r({ id: "crit", critical: true })]);
  assert.deepEqual(out.map((i) => i.id), ["crit", "unseen", "new", "old"]);
});
test("patient state says it in words, including a blocked message and an amended report", () => {
  assert.match(patientState(r({ status: "withheld", sensitive: true })), /sensitive/i);
  assert.match(patientState(r({ status: "withheld" })), /Held back/);
  assert.match(patientState(r({ releaseMode: "amended" })), /updated report sent/);
  assert.match(patientState(r({ releaseMode: "auto", patientNotice: "blocked" })), /no consent/);
  assert.match(patientState(r({ status: "superseded" })), /newer version/);
});
test("release button only for a held-back report and a holder of lab:order or lab:release", () => {
  assert.equal(canRelease(r({ status: "withheld" }), ["lab:view"]), false);
  assert.equal(canRelease(r({ status: "withheld" }), ["lab:order"]), true);
  assert.equal(canRelease(r({ status: "released" }), ["lab:release"]), false);
});
