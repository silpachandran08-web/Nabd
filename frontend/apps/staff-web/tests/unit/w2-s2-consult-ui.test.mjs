// Wave 2 slot s2 (CLN-050, CLN-033, CLN-019): the attachments panel is mounted on the consult route, the CSO alert tier screen
// is in the operator nav and its shipped rows match the V3880 seed, the CSO endpoint is in api/openapi.yaml.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { APP } from "./consultSource.mjs";

const repo = new URL("../../../../../", import.meta.url).pathname;
const read = (p) => readFileSync(p, "utf8");

test("CLN-050: the consult route mounts AttachmentsPanel, only for clinical:view, upload only with clinical:edit", () => {
  const tools = read(`${APP}components/consult/orders/ToolsAside.tsx`);
  assert.match(tools, /import AttachmentsPanel from "\.\.\/AttachmentsPanel"/);
  assert.match(tools, /can\("clinical:view"\) && <PanelBoundary panel="attachments"><AttachmentsPanel [^>]*visitId=\{entry\.id\}[^>]*canAttach=\{can\("clinical:edit"\)\}/);
});

test("CLN-033: the CSO alert tier screen is a nav item for kb_import:edit and posts the six shipped-pair form to the internal endpoint", () => {
  const surfaces = read(`${APP}(platform)/platform/surfaces.ts`);
  assert.match(surfaces, /id: "alertTiers", href: "\/platform\/alert-tiers"[^}]*perms: \["kb_import:edit"\]/);
  const page = read(`${APP}(platform)/platform/alert-tiers/page.tsx`);
  assert.match(page, /\/internal\/v1\/clinical\/alert-tiers\/\$\{region\}\/versions/);
  assert.match(page, /csoAckRef/);
  assert.match(page, /!allowed \? <RoleDenied/, "no form for an operator without kb_import:edit");
  // the shipped rows are the V3880 seed rows
  const sql = read(`${repo}db/migrations/V3880__cln033_alert_tiers.sql`);
  const seed = [...sql.matchAll(/\('(\w+)', '(\w+)', '(\w+)'\)/g)].map((m) => m.slice(1).join(":"));
  const shipped = [...page.slice(page.indexOf("const SHIPPED")).matchAll(/\["(\w+)", "(\w+)", "(\w+)"\]/g)].map((m) => m.slice(1).join(":"));
  assert.equal(shipped.length, 14);
  assert.deepEqual(shipped.sort(), [...new Set(seed)].filter((r) => !r.startsWith("interruptive")).sort());
});

test("CLN-033: the switch endpoint and its body are in api/openapi.yaml", () => {
  const y = read(`${repo}api/openapi.yaml`);
  assert.match(y, /\n {2}\/alert-tiers\/\{region\}\/versions:\n {4}servers: \[\{ url: https:\/\/api\.nabd\.health\/internal\/v1\/clinical/);
  assert.match(y, /x-required-permission: kb_import:edit\n {6}requestBody:\n {8}required: true\n {8}content: \{ application\/json: \{ schema: \{ \$ref: "#\/components\/schemas\/AlertTierVersionRequest"/);
  assert.match(y, /\n {4}AlertTierVersionRequest:/);
});

test("CLN-033: the interruptive modal is mounted by the Rx panel for a decider, and CLN-019 drug typeahead is mounted on the Rx pad", () => {
  assert.match(read(`${APP}components/consult/rx/RxPanel.tsx`), /<InterruptiveAlert warning=\{interrupt\.warning\}/);
  assert.match(read(`${APP}components/consult/RxPad.tsx`), /<DrugCombobox\s+id=\{`rx-drug-\$\{index\}`\}/);
});
