// PHL-057 lab front desk: duplicate flag, exact total, new-patient minimum, the request body and the wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labFrontDesk.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8"));
const test1 = (id, price = 100, name = id) => ({ kind: "test", id, code: id, name, price, testIds: [id] });
const panel = (id, ids, price = 300, name = id) => ({ kind: "panel", id, code: id, name, price, testIds: ids });
const np = (o = {}) => ({ name: "Asha Rao", phone: "+919800000001", ageYears: "34", gender: "female", confirmedNotDuplicate: false, ...o });
const state = (o = {}) => ({ patientId: "p1", newPatient: null, referrerId: null, referrerName: "", picks: [test1("hba1c")], method: "upi", reference: "", pay: true, ...o });

test("AC5: a panel plus an overlapping test, or two overlapping panels, is flagged before billing", () => {
  assert.deepEqual(m.duplicates([test1("chol"), test1("hba1c")]), []);
  assert.equal(m.duplicates([test1("chol", 100, "Cholesterol"), test1("chol", 100, "Cholesterol")]).length, 1);
  assert.deepEqual(m.duplicates([panel("lipid", ["chol", "hdl"], 300, "Lipid profile"), test1("chol", 100, "Cholesterol")]), [{ a: "Lipid profile", b: "Cholesterol" }]);
  assert.equal(m.duplicates([panel("a", ["x", "y"]), panel("b", ["y", "z"])]).length, 1);
  assert.equal(m.blocker(state({ picks: [panel("lipid", ["chol"]), test1("chol")] })), "duplicate");
});

test("the total adds up in whole paise", () => {
  const picks = [test1("a", 0.1), test1("b", 0.2), test1("c", 450.05)];
  assert.equal(m.totalMinor(picks), 45035);
  assert.equal(m.money(m.totalMinor(picks)), "450.35");
  assert.equal(m.money(0), "0.00");
});

test("AC2: a new patient needs only name, phone, age and sex; under 19 is not registered here", () => {
  assert.equal(m.newPatientError(np()), null);
  assert.equal(m.newPatientError(np({ name: " " })), "name");
  assert.equal(m.newPatientError(np({ phone: "12" })), "phone");
  assert.equal(m.newPatientError(np({ ageYears: "" })), "age");
  assert.equal(m.newPatientError(np({ ageYears: "121" })), "age");
  assert.equal(m.newPatientError(np({ ageYears: "18" })), "minor");
  assert.equal(m.newPatientError(np({ gender: "" })), "gender");
});

test("Register is blocked until a patient, the tests and no repeated test are there", () => {
  assert.equal(m.blocker(state({ patientId: null })), "patient");
  assert.equal(m.blocker(state({ patientId: null, newPatient: np({ name: "" }) })), "newPatient");
  assert.equal(m.blocker(state({ patientId: null, newPatient: np() })), null);
  assert.equal(m.blocker(state({ picks: [] })), "tests");
  assert.equal(m.blocker(state()), null);
});

test("AC1/AC3: the body names the patient, the referrer and one payment without an amount", () => {
  const b = m.walkInBody(state({ picks: [panel("lipid", ["chol"]), test1("hba1c")], referrerName: " Dr. Rao " }));
  assert.deepEqual(b.items, [{ panelId: "lipid" }, { testId: "hba1c" }]);
  assert.equal(b.patientId, "p1");
  assert.deepEqual(b.referrer, { name: "Dr. Rao" });
  assert.deepEqual(b.payments, [{ method: "upi" }], "the server settles the whole bill, tax included");
  assert.deepEqual(m.walkInBody(state({ referrerId: "r1", referrerName: "Dr. Rao", reference: " u1 " })).referrer, { id: "r1" }, "a picked doctor beats the typed name");
  assert.equal(m.walkInBody(state({ referrerId: "r1", reference: " u1 " })).payments[0].reference, "u1");
  assert.equal("referrer" in m.walkInBody(state()), false);
  assert.equal("payments" in m.walkInBody(state({ pay: false })), false);
  const n = m.walkInBody(state({ patientId: null, newPatient: np({ name: " Asha Rao ", ageYears: "34" }) }));
  assert.deepEqual(n.newPatient, { name: "Asha Rao", phone: "+919800000001", ageYears: 34, gender: "female" });
  assert.equal(m.walkInBody(state({ patientId: null, newPatient: np({ confirmedNotDuplicate: true }) })).newPatient.confirmedNotDuplicate, true);
});

test("the screen is wired: register grant, route, nav, calls, states and both languages", () => {
  const c = src("components/lab/LabFrontDesk.tsx");
  assert.match(c, /includes\("lab:register"\)/, "no grant: the no-access state, no form");
  for (const p of ["/lab/walk-ins", "/lab/referring-doctors"]) assert.ok(c.includes(p), p);
  for (const s of ["Skeleton", "ErrorState", "EmptyState"]) assert.match(c, new RegExp(s), `${s} state`);
  assert.match(src("(clinic)/lab/front-desk/page.tsx"), /LabFrontDesk/);
  assert.match(src("shell/navRegistry.ts"), /id: "lab-front-desk"[^}]*lab:register/);
  const en = msgs("en"), hi = msgs("hi");
  const keys = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? keys(v, `${p}${k}.`) : [`${p}${k}`]));
  assert.deepEqual(keys(hi.lab.frontDesk).sort(), keys(en.lab.frontDesk).sort(), "hi has every key en has");
  for (const k of c.matchAll(/\bt\(\s*"([\w.]+)"/g)) assert.ok(keys(en.lab.frontDesk).includes(k[1]), `en has ${k[1]}`);
  assert.ok(en.counterNav["lab-front-desk"].label && hi.counterNav["lab-front-desk"].label);
});
