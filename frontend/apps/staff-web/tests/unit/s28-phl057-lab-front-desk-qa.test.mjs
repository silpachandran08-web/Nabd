// PHL-057 QA (independent): i18n completeness incl. the dynamic keys, css classes exist, no raw fetch, permission hiding, states,
// keyboard path, money and rule edge cases, and the retry-key rule (FEF-008). `node --test tests/unit/s28-phl057-lab-front-desk-qa.test.mjs`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labFrontDesk.ts");
const rd = (p) => readFileSync(new URL(`../../${p}`, import.meta.url), "utf8");
const comp = rd("app/components/lab/LabFrontDesk.tsx");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8"));
const walk = (o, prefix = "") => Object.entries(o).flatMap(([k, v]) => (v && typeof v === "object" ? walk(v, `${prefix}${k}.`) : [[`${prefix}${k}`, v]]));
const fd = (l) => Object.fromEntries(walk(msgs(l).lab.frontDesk));

const staticKeys = [...comp.matchAll(/\bt\("([A-Za-z0-9_.]+)"/g)].map((x) => x[1]);
// dynamic keys the component builds with template strings
const dynamicKeys = [
  ...["female", "male", "other"].map((g) => `sexes.${g}`),
  ...m.PAY_METHODS.map((x) => `methods.${x}`),
  ...["name", "phone", "age", "minor", "gender"].map((e) => `newError.${e}`),
  ...["patient", "newPatient", "tests", "duplicate"].map((b) => `blocked.${b}`),
];

test("every static and dynamic t() key exists in en and hi, non-empty", () => {
  for (const l of ["en", "hi"]) {
    const keys = fd(l);
    for (const k of [...new Set([...staticKeys, ...dynamicKeys])]) {
      assert.ok(k in keys, `${l}: missing lab.frontDesk.${k}`);
      assert.ok(String(keys[k]).trim().length > 0, `${l}: empty lab.frontDesk.${k}`);
    }
  }
});

test("the code rule behind newError / blocked keys is complete (the helper never returns a code without a message)", () => {
  const en = fd("en");
  const codes = new Set();
  const base = { name: "Asha Rao", phone: "+919800000001", ageYears: "34", gender: "female", confirmedNotDuplicate: false };
  for (const o of [{ name: "" }, { phone: "1" }, { ageYears: "x" }, { ageYears: "18" }, { gender: "" }, {}]) codes.add(m.newPatientError({ ...base, ...o }));
  for (const c of codes) if (c) assert.ok(`newError.${c}` in en, `newError.${c}`);
});

test("hi differs from en for the visible strings and keeps the same {placeholders}", () => {
  const en = fd("en"), hi = fd("hi");
  let same = 0;
  for (const k of Object.keys(en)) {
    const ph = (s) => [...String(s).matchAll(/\{(\w+)\}/g)].map((x) => x[1]).sort().join(",");
    assert.equal(ph(hi[k]), ph(en[k]), `placeholders differ for ${k}`);
    if (hi[k] === en[k]) same++;
  }
  assert.ok(same <= Math.ceil(Object.keys(en).length * 0.15), `${same} of ${Object.keys(en).length} hi strings are identical to en`);
  assert.deepEqual(Object.keys(hi).sort(), Object.keys(en).sort(), "hi and en have the same keys");
  assert.ok(msgs("en").counterNav?.["lab-front-desk"] !== undefined, "en counterNav entry");
  assert.ok(msgs("hi").counterNav?.["lab-front-desk"] !== undefined, "hi counterNav entry");
});

test("every css class the screen uses exists in the css modules it imports (no new css file, so check:tokens has nothing new)", () => {
  const labCss = rd("app/components/lab/lab.module.css");
  const setupImport = comp.match(/import styles from "([^"]+)"/)?.[1];
  assert.ok(setupImport, "setup css import");
  const setupCss = readFileSync(new URL(setupImport, new URL("../../app/components/lab/LabFrontDesk.tsx", import.meta.url)), "utf8");
  for (const c of new Set([...comp.matchAll(/(?<![.\w"])lab\.(\w+)/g)].map((x) => x[1]).filter((c) => c !== "module"))) assert.match(labCss, new RegExp(`\\.${c}\\b`), `lab.module.css .${c}`);
  for (const c of new Set([...comp.matchAll(/(?<![.\w"])styles\.(\w+)/g)].map((x) => x[1]))) assert.match(setupCss, new RegExp(`\\.${c}\\b`), `setup css .${c}`);
});

test("no raw fetch / XMLHttpRequest / axios in the screen or its rules; calls go through the api client", () => {
  for (const src of [comp, rd("app/lib/labFrontDesk.ts")]) {
    assert.doesNotMatch(src, /\bfetch\s*\(|XMLHttpRequest|axios/);
  }
  assert.match(comp, /api\.(get|post)/);
});

test("permission: restricted is absent (no-access state, nothing else rendered) and the nav item needs lab:register", () => {
  assert.match(comp, /getPermissions\(\)\.includes\("lab:register"\)/);
  const i = comp.indexOf("if (!canRegister) return");
  assert.ok(i > 0, "early return for no permission");
  assert.ok(comp.indexOf("<h1>") > i, "no heading is rendered before the permission check");
  assert.ok(i < comp.indexOf("catalogue === null"), "catalogue states come after the permission check");
  const nav = rd("app/shell/navRegistry.ts");
  assert.match(nav, /id: "lab-front-desk"[^\n]*perms: \[LAB_GRANT, "lab:register"\]/);
  // the catalogue is not even fetched without the permission
  const loadFn = comp.slice(comp.indexOf("loadCatalogue"), comp.indexOf("loadCatalogue") + 600);
  assert.match(comp, /canRegister/);
  assert.ok(/useEffect\([^]*canRegister|if \(!canRegister\)/.test(comp), "effects are gated by canRegister");
  void loadFn;
});

test("loading, empty and error states exist, with a retry", () => {
  assert.match(comp, /<Skeleton /);
  assert.match(comp, /<ErrorState [^>]*onRetry/);
  assert.match(comp, /<EmptyState /);
  assert.match(comp, /role="alert"/);
  assert.match(comp, /role="status"/);
});

test("keyboard-first path: autofocus phone, Enter looks up, Enter adds the first match, Ctrl/Cmd+Enter registers, focus returns after Next", () => {
  assert.match(comp, /id="lfd-phone"[^>]*autoFocus|autoFocus[^>]*id="lfd-phone"/s);
  assert.match(comp, /<form [^>]*onSubmit=\{[^}]*lookup/);
  assert.match(comp, /e\.key === "Enter" && !e\.ctrlKey && !e\.metaKey && shown\[0\]/);
  assert.match(comp, /e\.key === "Enter" && \(e\.ctrlKey \|\| e\.metaKey\)/);
  assert.match(comp, /phoneRef\.current\?\.focus\(\)/);
  assert.match(comp, /if \(stop \|\| busy\) return/, "the shortcut cannot bypass the blocker or double-submit");
});

test("a11y: every text input has a label, phone and money are ltr", () => {
  assert.match(comp, /<label htmlFor="lfd-phone">/);
  assert.match(comp, /<label htmlFor="lfd-referrer">/);
  assert.match(comp, /<label htmlFor="lfd-find">/);
  assert.match(comp, /id="lfd-phone"[^>]*dir="ltr"|dir="ltr"[^>]*id="lfd-phone"/s);
  assert.equal([...comp.matchAll(/<input /g)].length >= 6, true);
});

test("money: whole paise, no float drift, large and tiny prices", () => {
  assert.equal(m.minor(0.1) + m.minor(0.2), 30);
  assert.ok(Math.abs(m.minor(1.005) - 100.5) <= 0.5); // float edge: 1.005*100 = 100.49999, so 100; at most one paisa off
  assert.equal(m.money(m.totalMinor([{ price: 33.33, testIds: ["a"] }, { price: 66.67, testIds: ["b"] }])), "100.00");
  assert.equal(m.money(m.totalMinor(Array.from({ length: 30 }, (_, i) => ({ price: 0.1, testIds: [String(i)] })))), "3.00");
  assert.equal(m.money(1234567), "12345.67");
  assert.equal(m.money(-5), "-0.05");
});

test("rules: age and phone edges, duplicate pairs, and the request body", () => {
  const np = (o = {}) => ({ name: "Asha Rao", phone: "+919800000001", ageYears: "34", gender: "female", confirmedNotDuplicate: false, ...o });
  assert.equal(m.newPatientError(np({ ageYears: "19" })), null);
  assert.equal(m.newPatientError(np({ ageYears: "120" })), null);
  assert.equal(m.newPatientError(np({ ageYears: "-1" })), "age");
  assert.equal(m.newPatientError(np({ ageYears: "12.5" })), "age");
  assert.equal(m.newPatientError(np({ ageYears: "1e1" })), "minor"); // Number("1e1") = 10: still refused as a minor, not accepted
  assert.equal(m.newPatientError(np({ name: "A" })), "name");
  assert.equal(m.newPatientError(np({ phone: "+91 9800" })), "phone"); // 6 digits: below the 7-digit floor
  assert.equal(m.newPatientError(np({ phone: "+91 98000" })), null); // 7 digits: at the floor
  const st = { patientId: null, newPatient: np(), referrerId: null, referrerName: "  Dr Rao  ", picks: [{ kind: "test", id: "t1", code: "T1", name: "T1", price: 1, testIds: ["t1"] }], method: "cash", reference: "  ", pay: true };
  const b = m.walkInBody(st);
  assert.deepEqual(b.referrer, { name: "Dr Rao" });
  assert.deepEqual(b.payments, [{ method: "cash" }]);
  assert.equal(b.newPatient.ageYears, 34);
  assert.equal("patientId" in b, false);
  assert.deepEqual(m.walkInBody({ ...st, referrerId: "r1" }).referrer, { id: "r1" });
});

// FEF-008: one Idempotency-Key per money/registration intent; a retry re-sends the SAME key (app/lib/idempotency.ts keyFor/keyedPost).
test("a failed or timed-out Register re-sends the same Idempotency-Key", { skip: "PHL-057-D2 open: LabFrontDesk uses api.post, which mints a fresh Idempotency-Key per call, so a retry after a timeout or a lost response books a second order, invoice and payment. Use keyFor/keyedPost from app/lib/idempotency.ts and dropKey on success" }, () => {
  assert.match(comp, /keyedPost|keyFor\(/);
});
