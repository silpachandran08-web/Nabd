// IDC-037: the registration badge on the staff list. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";

const { registrationBadge } = await import("../../app/(clinic)/staff/registrationBadge.ts");

test("no registrations, or only rejected ones, show no badge", () => {
  assert.equal(registrationBadge(undefined), null);
  assert.equal(registrationBadge([]), null);
  assert.equal(registrationBadge([{ id: "1", registry: "NMC", state: "rejected" }]), null);
});
test("a verified registration shows the registry and its expiry", () => {
  assert.deepEqual(registrationBadge([{ id: "1", registry: "HPR", validUntil: "2028-03-31", state: "verified" }]), { label: "Verified · HPR · until 2028-03-31", tone: "ok" });
});
test("verified beats expired and pending; the latest end date wins", () => {
  const b = registrationBadge([
    { id: "1", registry: "NMC", validUntil: "2020-01-01", state: "expired" },
    { id: "2", registry: "DHA", validUntil: "2027-01-01", state: "verified" },
    { id: "3", registry: "SCFHS", validUntil: "2029-01-01", state: "verified" },
    { id: "4", registry: "QCHP", state: "pending" },
  ]);
  assert.equal(b.label, "Verified · SCFHS · until 2029-01-01");
});
test("expired shows in the danger tone and pending as under review", () => {
  assert.deepEqual(registrationBadge([{ id: "1", registry: "DHA", validUntil: "2026-01-02", state: "expired" }]), { label: "Expired · DHA · 2026-01-02", tone: "danger" });
  assert.deepEqual(registrationBadge([{ id: "1", registry: "MOHAP", state: "pending" }]), { label: "Registration under review · MOHAP", tone: "warn" });
});
test("an open-ended verified registration has no expiry text", () => {
  assert.equal(registrationBadge([{ id: "1", registry: "HPR", state: "verified" }]).label, "Verified · HPR");
});
