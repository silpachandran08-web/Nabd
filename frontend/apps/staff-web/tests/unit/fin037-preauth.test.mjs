// FIN-037: the pre-auth board's logic (status tones, SLA timer, form parsing/validation, package flags, error keys). Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const m = await import("../../app/lib/preauth.ts");
const read = (p) => readFileSync(new URL(p, import.meta.url), "utf8");

test("every status has a tone: approved ok, waiting warn, rejected/expired bad, the rest muted", () => {
  assert.deepEqual(m.STATUSES.map(m.statusTone), ["muted", "warn", "warn", "ok", "ok", "bad", "muted", "bad"]);
  assert.equal(m.isApproved("partially_approved"), true);
  assert.equal(m.isApproved("submitted"), false);
});

test("the insurer's timer: minutes left, then late; none when the market sets none or the request is decided", () => {
  const now = Date.parse("2026-12-07T10:00:00Z");
  assert.deepEqual(m.slaState({ status: "submitted", slaDueAt: "2026-12-07T10:45:00Z" }, now), { kind: "left", minutes: 45 });
  assert.deepEqual(m.slaState({ status: "queried", slaDueAt: "2026-12-07T09:30:00Z" }, now), { kind: "late", minutes: 30 });
  assert.equal(m.slaState({ status: "submitted", slaDueAt: null }, now).kind, "none");
  assert.equal(m.slaState({ status: "approved", slaDueAt: "2026-12-07T09:00:00Z" }, now).kind, "none");
});

test("diagnosis and procedures are read from plain text; a code is optional", () => {
  assert.deepEqual(m.parseDiagnosis("k35.80, K35.80  e11.9\nI10"), ["K35.80", "E11.9", "I10"]);
  assert.deepEqual(m.parseProcedures("PKG-1 - Appendicectomy\nDressing change\n\n"), [{ code: "PKG-1", description: "Appendicectomy" }, { description: "Dressing change" }]);
});

test("the form names what is wrong, and the request carries exact amounts as text (no float)", () => {
  assert.deepEqual(m.validateForm(m.EMPTY_FORM), ["policy", "diagnosis", "procedures", "amount", "documents"]);
  const ok = { policyId: "p1", diagnosis: "K35.80", procedures: "Appendicectomy", amount: "45000.50", documentIds: ["d1"] };
  assert.deepEqual(m.validateForm(ok), []);
  assert.deepEqual(m.validateForm({ ...ok, diagnosis: "not a code" }), ["diagnosis"]);
  assert.deepEqual(m.validateForm({ ...ok, amount: "100.005" }), ["amount"]);
  assert.equal(m.validAmount("0"), false);
  assert.equal(m.validAmount("12.345", 3), true);
  const body = m.toRequest("v1", ok);
  assert.equal(body.estimatedAmount, "45000.50");
  assert.deepEqual(body.diagnosisCodes, ["K35.80"]);
});

test("procedures outside a government scheme's package are the ones flagged false (null = not a scheme)", () => {
  const procs = [{ code: "A", description: "a", inPackage: true }, { code: "B", description: "b", inPackage: false }, { code: null, description: "c", inPackage: null }];
  assert.deepEqual(m.outsidePackage(procs).map((p) => p.code), ["B"]);
});

test("amounts come out in major units of the request's currency, never a hard-coded one", () => {
  assert.equal(m.major(3_000_000, "XXX"), 30000);
  assert.deepEqual(m.countByStatus([{ status: "draft" }, { status: "draft" }, { status: "approved" }]), { draft: 2, approved: 1 });
});

test("server codes map to the board's messages", () => {
  const e = (code, status = 409) => ({ status, problem: { code } });
  assert.equal(m.preauthErrorKey(e("MISSING_REQUIRED_DOCS", 422)), "missingDocs");
  assert.equal(m.preauthErrorKey(e("OPEN_PREAUTH_EXISTS")), "openExists");
  assert.equal(m.preauthErrorKey(e("PREAUTH_NOT_APPROVED")), "notApproved");
  assert.equal(m.preauthErrorKey(e("NO_OPEN_QUERY")), "noOpenQuery");
  assert.equal(m.preauthErrorKey(e("POLICY_EXPIRED", 422)), "policy");
  assert.equal(m.preauthErrorKey({ status: 403 }), "forbidden");
  assert.equal(m.preauthErrorKey(new Error("x")), "generic");
});

test("restricted controls are absent, not disabled; every error key and status has a string in en and hi", () => {
  const src = read("../../app/(clinic)/billing/preauth/PreauthBoard.tsx");
  assert.match(src, /can\("insurance:edit"\)/);
  assert.doesNotMatch(src, /disabled=\{!can\(/);
  assert.doesNotMatch(src, /\bfetch\(|authedFetch/); // check:raw-api
  for (const lang of ["en", "hi"]) {
    const t = JSON.parse(read(`../../../../packages/i18n/messages/${lang}/billing.json`)).preauth;
    for (const s of m.STATUSES) assert.ok(t.status[s], `${lang} status.${s}`);
    for (const k of ["generic", "forbidden", "missingDocs", "openExists", "notApproved", "noOpenQuery", "notAvailable", "payerNotOnboarded", "procedureCode", "invalidAmount", "notCancellable", "policy"]) assert.ok(t.errors[k], `${lang} errors.${k}`);
    for (const k of ["policy", "diagnosis", "procedures", "amount", "documents"]) assert.ok(t.form.errors[k], `${lang} form.errors.${k}`);
    const c = JSON.parse(read(`../../../../packages/i18n/messages/${lang}/common.json`));
    assert.ok(c.insurance.cover.requestPreauth, `${lang} requestPreauth`);
  }
});
