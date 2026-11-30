// PHL-048 pathologist validation: the pick rules, PIN and amendment checks, refusal messages, nav gating and the screen's states. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { navFor, LAB_GRANT } from "../../app/shell/navRegistry.ts";

const m = await import("../../app/lib/labValidate.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const res = (o = {}) => ({ id: "r1", testCode: "K", testName: "Potassium", value: 4.1, unit: "mmol/L", flag: "N", deltaFlag: false, calculated: false, qcStatus: "none", ownEntry: false, status: "entered", ...o });
const sample = (results) => ({ sampleId: "s1", accession: "L-1", orderId: "o1", patientId: "p1", priority: "routine", results });
const ent = { modules: [{ code: "lab", enabled: true }], killedFeatures: [], seatLimit: null };

test("AC2: a result the person entered cannot be picked unless the lab runs single-person mode", () => {
  assert.match(m.blockReason(res({ ownEntry: true }), false), /another person/);
  assert.equal(m.blockReason(res({ ownEntry: true }), true), null);
  assert.deepEqual(m.selectable(sample([res(), res({ id: "r2", ownEntry: true })]), false), ["r1"]);
  assert.deepEqual(m.selectable(sample([res(), res({ id: "r2", ownEntry: true })]), true), ["r1", "r2"]);
  assert.equal(m.refusal(403, "https://nabd/problems/same-user-validation"), "You entered one of these results. Another person must validate it.");
});

test("AC4: a failed QC run blocks the analyte with the server's wording", () => {
  assert.equal(m.blockReason(res({ qcStatus: "failed" }), true), "QC failed for analyte Potassium");
  assert.deepEqual(m.selectable(sample([res({ qcStatus: "failed" })]), true), []);
  assert.equal(m.refusal(409, "qc-failed"), null, "the server's detail names the analyte");
});

test("AC1: the PIN step-up is 4 to 8 digits; critical flags are highlighted", () => {
  assert.equal(m.pinProblem("1234"), null);
  assert.ok(m.pinProblem("12"));
  assert.ok(m.pinProblem("12a4"));
  assert.equal(m.refusal(422, "pin-invalid"), "Your PIN was not accepted. Nothing was changed.");
  assert.ok(m.isCritical("C") && m.isCritical("HH") && m.isCritical("LL"));
  assert.ok(!m.isCritical("H") && !m.isCritical(null));
  assert.equal(m.valueText(res()), "4.1 mmol/L");
});

test("AC3: an amendment needs the value, a reason and the PIN; a numeric test sends a number", () => {
  assert.deepEqual(m.amendBody({ value: "4,6", reason: " haemolysed ", pin: "1234" }, true), { body: { value: 4.6, reason: "haemolysed", pin: "1234" } });
  assert.deepEqual(m.amendBody({ value: "pos", reason: "r", pin: "1234" }, false), { body: { valueText: "pos", reason: "r", pin: "1234" } });
  assert.equal(m.amendBody({ value: "", reason: "r", pin: "1234" }, true).problem, "Enter the corrected value");
  assert.equal(m.amendBody({ value: "x", reason: "r", pin: "1234" }, true).problem, "Enter a number");
  assert.equal(m.amendBody({ value: "4.6", reason: " ", pin: "1234" }, true).problem, "Enter the reason for the amendment");
  assert.ok(m.amendBody({ value: "4.6", reason: "r", pin: "1" }, true).problem);
  assert.equal(m.refusal(409, "not-released"), "Only a released result can be amended.");
});

test("permission-absent: Validation is in the nav only with lab:validate, and the screen shows nothing else without it", () => {
  const has = (perms) => navFor({ perms, owner: false, ent }).items.some((i) => i.id === "lab-validate");
  assert.equal(has([LAB_GRANT]), false);
  assert.equal(has([LAB_GRANT, "lab:validate"]), true);
  const s = src("components/lab/LabValidate.tsx");
  assert.match(s, /getPermissions\(\)\.includes\("lab:validate"\)/);
  assert.match(s, /if \(!canValidate\) return <main><EmptyState/);
  assert.match(src("(clinic)/lab/validate/page.tsx"), /<PlannedScreen id="lab-validate"><LabValidate \/><\/PlannedScreen>/);
});

test("the screen has loading, empty and error states and calls the PHL-048 endpoints", () => {
  const s = src("components/lab/LabValidate.tsx");
  for (const x of ["<Skeleton", "<EmptyState", "<ErrorState", "/lab/validation?view=", "/validation`", "/amendments`", "Amended"]) assert.ok(s.includes(x), x);
});
