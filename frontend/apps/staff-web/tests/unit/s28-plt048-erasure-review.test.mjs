// PLT-048: the owner's erasure review: deleted vs retained per class, who may approve, the error keys, the strings in en and hi.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { canApproveErasure, erasureProblem, erasureSummary } from "../../app/(clinic)/compliance/privacyRules.ts";

const msgs = (loc) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${loc}/common.json`, import.meta.url), "utf8")).privacyRequests;
const row = (table, action, rows, dataClass = null) => ({ module: "m", table, action, dataClass, rows });
const retention = [{ dataClass: "clinical", years: 3, basis: "x" }, { dataClass: "tax", years: null, basis: "x" }];

test("the summary counts deleted and de-identified rows and groups retained rows per class with their years", () => {
  const s = erasureSummary({ retention, tables: [row("whatsapp_messages", "delete", 4), row("waitlist_entries", "delete", 1), row("patients", "deidentify", 1),
    row("clinical_notes", "retain", 2, "clinical"), row("prescriptions", "retain", 1, "clinical"), row("invoices", "retain", 1, "tax"), row("consents", "retain", 0, "consent")] });
  assert.deepEqual(s, { erased: 5, deidentified: 1, retained: [{ dataClass: "clinical", rows: 3, years: 3 }, { dataClass: "tax", rows: 1, years: null }] });
});

test("a class with no rows is not listed as retained", () => {
  assert.deepEqual(erasureSummary({ retention, tables: [row("clinical_notes", "retain", 0, "clinical")] }).retained, []);
});

test("only an unapproved, unblocked, open erasure can be approved", () => {
  const free = { approvedAt: null, blockedReason: null };
  assert.equal(canApproveErasure({ type: "erasure", status: "received" }, free), true);
  assert.equal(canApproveErasure({ type: "access", status: "received" }, free), false);
  assert.equal(canApproveErasure({ type: "erasure", status: "awaiting_notice" }, { approvedAt: "2027-01-01T00:00:00Z", blockedReason: null }), false);
  assert.equal(canApproveErasure({ type: "erasure", status: "received" }, { approvedAt: null, blockedReason: "LEGAL_HOLD" }), false);
  assert.equal(canApproveErasure({ type: "erasure", status: "completed" }, free), false);
  assert.equal(canApproveErasure({ type: "erasure", status: "received" }, null), false);
});

test("a refused approval maps to the server's code, then to the status", () => {
  assert.equal(erasureProblem(409, "LEGAL_HOLD"), "legalHold");
  assert.equal(erasureProblem(409, "INVALID_STATE"), "invalidState");
  assert.equal(erasureProblem(422, "NO_MOBILE"), "noMobile");
  assert.equal(erasureProblem(422, "TEMPLATE_NOT_SENDABLE"), "templateNotSendable");
  assert.equal(erasureProblem(403, "STEP_UP_REQUIRED"), "stepUp");
  assert.equal(erasureProblem(403), "forbidden");
  assert.equal(erasureProblem(0), "generic");
});

test("every erasure string exists in English and Hindi, and every error key the rules can return has text (no ar catalogue exists for common)", () => {
  const flat = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? flat(v, `${p}${k}.`) : [`${p}${k}`]));
  const en = flat(msgs("en").erasure).sort();
  assert.deepEqual(flat(msgs("hi").erasure).sort(), en);
  for (const k of ["legalHold", "invalidState", "noMobile", "templateNotSendable", "stepUp", "forbidden", "generic"]) assert.ok(en.includes(`problem.${k}`), k);
  for (const loc of ["en", "hi"]) for (const k of flat(msgs(loc).erasure)) assert.ok(k.split(".").reduce((o, p) => o[p], msgs(loc).erasure).length > 0, `${loc} ${k}`);
});
