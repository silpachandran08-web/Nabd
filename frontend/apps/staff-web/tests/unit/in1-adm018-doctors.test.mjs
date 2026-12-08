// ADM-018: the Multi-facility doctors tab lists only people with a linked Practitioner, never invitees, sorted by name.
import { test } from "node:test";
import assert from "node:assert/strict";
const { doctorRows } = await import("../../app/(clinic)/staff/multiFacility.ts");

const staff = [{ id: "b", name: "Zed", status: "active" }, { id: "a", name: "Amir", status: "active" }, { id: "c", name: "Cy", status: "invited" }, { id: "d", name: "Dee", status: "active" }];
const regs = [
  { staffId: "b", practitionerId: "p1", registrations: [{ id: "r1", registry: "NMC", state: "verified", validUntil: "2030-01-01" }] },
  { staffId: "a", practitionerId: "p2", registrations: [{ id: "r2", registry: "HPR", state: "pending" }] },
  { staffId: "c", practitionerId: "p3", registrations: [] },
];
test("only linked, non-invited people, sorted, with the registration badge", () => {
  const rows = doctorRows(staff, regs);
  assert.deepEqual(rows.map((r) => r.name), ["Amir", "Zed"]);
  assert.equal(rows[0].badge.tone, "warn");
  assert.equal(rows[1].badge.tone, "ok");
});
test("nobody linked gives an empty list", () => assert.deepEqual(doctorRows(staff, []), []));
