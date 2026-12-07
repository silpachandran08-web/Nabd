// ADM-019: delegation form rules, status labels, request body, and that the controls are absent without staff:edit.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { delegationBody, delegationStatus, formIssue, maxUntil } from "../../app/lib/delegation.ts";

const now = new Date("2026-10-01T09:00:00");
const ok = { staffId: "s1", roleId: "r1", until: "2026-10-24T18:00", reason: "On leave" };

test("form: needs colleague, role, reason and a future end within 30 days", () => {
  assert.equal(formIssue(ok, now), null);
  assert.ok(formIssue({ ...ok, staffId: "" }, now));
  assert.ok(formIssue({ ...ok, roleId: "" }, now));
  assert.ok(formIssue({ ...ok, reason: "  " }, now));
  assert.match(formIssue({ ...ok, until: "2026-09-30T10:00" }, now), /future/);
  assert.match(formIssue({ ...ok, until: "2026-11-15T10:00" }, now), /30 days/);
  assert.ok(maxUntil(now) < "2026-10-31T09:00");
});

test("status: active, expired (window passed or auto-expired row), revoked", () => {
  assert.equal(delegationStatus({ active: true, revokedAt: null, revokedReason: null }), "active");
  assert.equal(delegationStatus({ active: false, revokedAt: null, revokedReason: null }), "expired");
  assert.equal(delegationStatus({ active: false, revokedAt: "x", revokedReason: "expired" }), "expired");
  assert.equal(delegationStatus({ active: false, revokedAt: "x", revokedReason: "admin_revoke" }), "revoked");
});

test("body names the staff and role and sends an ISO instant", () => {
  const b = delegationBody(ok);
  assert.deepEqual(Object.keys(b).sort(), ["delegatedRoleId", "expiresAt", "reason", "staffId"]);
  assert.match(b.expiresAt, /Z$/);
});

test("panel: create and revoke controls only render with canEdit", () => {
  const src = readFileSync(new URL("../../app/components/staff/DelegationsPanel.tsx", import.meta.url), "utf8");
  assert.match(src, /canEdit && <button .*New delegation/);
  assert.match(src, /canEdit && st === "active"/);
  assert.match(src, /\/roles\/delegations\/grantable/);
});
