// FEF-019 / FEF-058 gap close: role-matrix sweep over every route, owner + doctor direct-URL gate, token-refresh nav change,
// live (SSE) badge path and the responsive shell. Node-only (no browser): the Playwright sweep stays a CI follow-up.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync, existsSync, statSync } from "node:fs";
import { join, dirname } from "node:path";
import { navFor, counterRouteState, bottomNavSplit, NAV, itemVisible, isActive } from "../../app/shell/navRegistry.ts";
import { createApplier } from "../../../../packages/api-client/sse/patch.ts";

const APP = join(import.meta.dirname, "../../app");
const MODULES = ["queue_eta", "whatsapp_booking", "emr_erx", "billing", "pharmacy_external", "pharmacy_inhouse", "lab", "packages", "branded_site", "hr", "insurance", "ipd", "patient_app", "ai_safety", "teleconsult"];
const entWith = (codes) => ({ modules: MODULES.map((code) => ({ code, enabled: codes.includes(code) })), killedFeatures: [], seatLimit: null });
const ALL = entWith(MODULES);
const OWNER_PERMS = ["reports:view", "queue:view", "billing:view", "packages:view", "staff:view", "setup:view", "compliance:view"];
const gate = (role, perms, ent, path, settled = true) => counterRouteState(role, { perms, owner: role === "owner", ent }, path, settled);

test("owner direct URL: a module the plan lacks, or a grant the owner lacks, shows no-access (FEF-058 AC2)", () => {
  assert.equal(gate("owner", OWNER_PERMS, entWith(MODULES.filter((m) => m !== "branded_site")), "/booking-page").kind, "blocked");
  assert.equal(gate("owner", OWNER_PERMS, ALL, "/booking-page").kind, "open");
  assert.equal(gate("owner", OWNER_PERMS.filter((p) => p !== "staff:view"), ALL, "/hr").kind, "blocked");
  assert.equal(gate("owner", OWNER_PERMS.filter((p) => p !== "reports:view"), ALL, "/overview").kind, "blocked");
  assert.equal(gate("owner", OWNER_PERMS, ALL, "/overview").kind, "open");
  assert.equal(gate("owner", OWNER_PERMS, null, "/payouts", false).kind, "wait"); // entitlements not answered yet: no fetch, neutral skeleton
  assert.equal(gate("owner", OWNER_PERMS, null, "/payouts", true).kind, "unverified"); // fail closed
  assert.equal(gate("owner", OWNER_PERMS, null, "/consult-unlisted", true).kind, "open"); // not an owner area: untouched
});

test("doctor direct URL: the teleconsult screen needs its module, the queue its grant", () => {
  const docPerms = ["clinical:edit", "queue:view", "patients:view"];
  const tele = NAV.doctor.find((i) => i.href === "/tele");
  assert.ok(tele, "doctor nav has the teleconsult item");
  {
    assert.equal(gate("doctor", docPerms, entWith(MODULES.filter((m) => m !== "teleconsult")), "/tele").kind, "blocked");
    assert.equal(gate("doctor", docPerms, ALL, "/tele").kind, "open");
  }
});

test("role-matrix sweep: every nav item of every role is absent without its grant or module, present with both (FEF-019 AC2)", () => {
  for (const [role, items] of Object.entries(NAV)) for (const it of items) {
    const withAll = itemVisible(it, it.perms, ALL);
    assert.equal(withAll, true, `${role}/${it.id} visible with its grants`);
    for (const p of it.perms) assert.equal(itemVisible(it, it.perms.filter((x) => x !== p), ALL), false, `${role}/${it.id} absent without ${p}`);
    if (it.planned) assert.equal(itemVisible(it, it.perms, entWith([])), false, `${role}/${it.id} absent when its module is off`);
  }
});

// Every (clinic) route is gated before it fetches: its own page/layout holds AccessGate/<Can>/PlannedScreen, or the shell RouteGate covers it through a nav item.
test("route sweep: no clinic page is left without a gate", () => {
  const root = join(APP, "(clinic)"), GATE = /AccessGate|RouteGate|PlannedScreen|<Can\b|usePermissions/;
  const navHrefs = Object.values(NAV).flat().map((i) => i.href.split("?")[0]);
  const EXEMPT = new Set(["[...slug]", "account", "qa-throw", "consult/rx/[id]/print"]); // not-found, self-service, QA fixture, print of an already-authorised document
  const pages = [];
  (function walk(d) { for (const f of readdirSync(d)) { const p = join(d, f); statSync(p).isDirectory() ? walk(p) : f === "page.tsx" && pages.push(p); } })(root);
  const ungated = pages.filter((p) => {
    const route = dirname(p).slice(root.length + 1);
    if (EXEMPT.has(route)) return false;
    for (let d = dirname(p); ; d = dirname(d)) {
      const files = [d === dirname(p) ? p : null, join(d, "layout.tsx")].filter((f) => f && existsSync(f));
      if (files.some((f) => GATE.test(readFileSync(f, "utf8")))) return false;
      if (d === root) break;
    }
    return !navHrefs.some((h) => h === `/${route}`);
  });
  assert.deepEqual(ungated.map((p) => p.slice(root.length + 1)), []);
  // the shell wraps every route in RouteGate, which now covers owner and doctor
  assert.match(readFileSync(join(APP, "AppShell.tsx"), "utf8"), /<RouteGate>\{children\}<\/RouteGate>/);
});

test("token refresh: a changed grant list changes the nav and the route gate with no re-login (FEF-019 AC4)", () => {
  const before = navFor({ perms: ["queue:view", "queue:create"], owner: false, ent: ALL });
  const after = navFor({ perms: ["queue:view", "queue:create", "billing:view", "billing:create"], owner: false, ent: ALL });
  assert.notDeepEqual(before.items.map((i) => i.id), after.items.map((i) => i.id));
  const src = readFileSync(join(APP, "lib/usePermissions.ts"), "utf8");
  const ms = Number(/RECHECK_MS = ([\d_]+)/.exec(src)?.[1].replace(/_/g, ""));
  assert.ok(ms > 0 && ms <= 60_000, "the token is re-read at least once a minute, well inside the 15-minute refresh");
  assert.match(src, /useSyncExternalStore/);
  assert.match(readFileSync(join(APP, "shell/useShellNav.ts"), "utf8"), /usePermissions\(\)/); // nav derives from the live permission state
});

test("no-access is the shared state, never a disabled control (FEF-019 AC3)", () => {
  const gateSrc = readFileSync(join(APP, "components/ui/AccessGate.tsx"), "utf8");
  assert.match(gateSrc, /!can\(permission\)\) return <main><EmptyState icon="shield"/);
  assert.doesNotMatch(gateSrc, /disabled/);
  assert.match(readFileSync(join(APP, "components/ui/Can.tsx"), "utf8"), /ready && list\.some\(can\) \? <>\{children\}<\/> : null/);
});

test("live badge path: a queue SSE event invalidates the cache the nav badges read (FEF-058 AC3)", () => {
  const invalidated = [];
  const cache = { getQueriesData: () => [], setQueryData() {}, invalidateQueries: ({ queryKey }) => invalidated.push(queryKey) };
  const apply = createApplier(cache, (r) => ["t", "x", r]);
  const res = apply({ event: "delta", data: { type: "visit.queue_entry.checked_in.v1", id: "q1", v: 1 } });
  assert.ok(res.includes("queue"));
  assert.deepEqual(invalidated[0], ["t", "x", "queue"]);
  // owner nav reads the same queue query, and the live provider subscribes an owner with queue:view to the queue topic
  assert.match(readFileSync(join(APP, "shell/useNavBadges.ts"), "utf8"), /role === "owner"[^\n]*queueQuery|queueQuery\(\), enabled: \(role === "reception" \|\| role === "owner"/);
  assert.match(readFileSync(join(APP, "lib/live.tsx"), "utf8"), /perms\.includes\("queue:view"\)\) t\.push\("queue"/);
});

test("responsive shell: desktop sidebar, tablet icon rail, phone bottom nav with the top 4 + More (FEF-058 AC4)", () => {
  const six = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16];
  assert.deepEqual(bottomNavSplit(six).primary, [1, 2, 3, 4]);
  assert.equal(bottomNavSplit(six).more.length, 12);
  assert.deepEqual(bottomNavSplit([1, 2, 3, 4, 5]).more, []);
  const css = readFileSync(join(APP, "clinicNav.module.css"), "utf8");
  assert.match(css, /@media \(--bp-tablet\)/);
  assert.match(css, /@media \(--bp-phone\)[\s\S]*\.bottomNav\s*\{[^}]*display: flex/);
  assert.match(css, /\.bottomNav \{ display: none; \}/); // hidden outside the phone breakpoint
  const nav = readFileSync(join(APP, "ClinicNav.tsx"), "utf8");
  assert.match(nav, /bottomNavSplit\(entries\)/);
});
