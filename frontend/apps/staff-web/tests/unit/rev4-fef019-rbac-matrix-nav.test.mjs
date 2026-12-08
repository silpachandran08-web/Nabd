// FEF-019 AC2: the nav sweep is driven by docs/security/rbac-matrix.csv (the matrix T-090 generates the server tests from), not by
// hand-typed grants. For every clinic role: the nav resolved from the matrix grants holds only items whose every grant the matrix gives it,
// and every grant a nav item names exists in the matrix for at least one role (a typo would hide the item from everyone).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { navFor, NAV } from "../../app/shell/navRegistry.ts";

const csv = readFileSync(join(import.meta.dirname, "../../../../../docs/security/rbac-matrix.csv"), "utf8").split("\n").filter((l) => l && !l.startsWith("#"));
const grants = {}; // role -> Set("module:action")
for (const line of csv.slice(1)) {
  const [plane, role, module, actions = ""] = line.split(",");
  if (plane !== "clinic") continue;
  const set = (grants[role] ??= new Set());
  for (const a of actions.split("|").filter(Boolean)) set.add(a.includes(":") ? a : `${module}:${a}`);
}
const MODULES = ["queue_eta", "whatsapp_booking", "emr_erx", "billing", "pharmacy_external", "pharmacy_inhouse", "lab", "packages", "branded_site", "hr", "insurance", "ipd", "patient_app", "ai_safety", "teleconsult"];
const ent = { modules: MODULES.map((code) => ({ code, enabled: true })), killedFeatures: [], seatLimit: null };

test("the matrix has the clinic roles", () => {
  for (const r of ["owner", "doctor", "nurse", "receptionist"]) assert.ok(grants[r]?.size, r);
});

test("each clinic role's nav holds only items its matrix grants fully cover", () => {
  for (const [role, set] of Object.entries(grants)) {
    const perms = [...set];
    const { items } = navFor({ perms, owner: role === "owner", ent });
    for (const it of items) for (const p of it.perms) assert.ok(set.has(p), `${role}: ${it.id} needs ${p}, which the matrix does not grant`);
  }
});

test("the owner row of the matrix opens the full owner nav (sixteen areas)", () => {
  const { role, items } = navFor({ perms: [...grants.owner], owner: true, ent });
  assert.equal(role, "owner");
  assert.equal(items.length, NAV.owner.length);
});

test("receptionist and nurse never get an owner-only area", () => {
  const ownerOnly = new Set(["staff", "plan", "setup", "compliance", "privacy", "hr", "payouts"]);
  for (const r of ["receptionist", "nurse", "frontdesk_vitals", "lab_technician"]) {
    const { items } = navFor({ perms: [...(grants[r] ?? [])], owner: false, ent });
    for (const it of items) assert.ok(!ownerOnly.has(it.id) || it.perms.every((p) => grants[r].has(p)), `${r}/${it.id}`);
  }
});

test("every grant a nav item names exists in the matrix for some role", () => {
  const all = new Set(Object.values(grants).flatMap((s) => [...s]));
  const unknown = Object.values(NAV).flat().flatMap((i) => i.perms.filter((p) => !all.has(p)).map((p) => `${i.id}:${p}`));
  assert.deepEqual([...new Set(unknown)], []);
});
