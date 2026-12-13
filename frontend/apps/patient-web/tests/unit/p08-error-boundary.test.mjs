// P-08: the patient error boundaries pick the right language and every language has the copy.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { ERROR_COPY_LOADERS, errorLocale } = await import("../../app/lib/errorCopy.ts");
const { PATIENT_LOCALES } = await import("../../app/lib/patientLocales.ts");

test("one loader per patient language", () => {
  assert.deepEqual(Object.keys(ERROR_COPY_LOADERS).sort(), [...PATIENT_LOCALES].sort());
});
test("locale: page lang first, then browser languages, then English", () => {
  assert.equal(errorLocale("kn"), "kn");
  assert.equal(errorLocale("hi-Latn", ["te"]), "hi-Latn");
  assert.equal(errorLocale("xx", ["te-IN", "en"]), "te");
  assert.equal(errorLocale(null, []), "en");
  assert.equal(errorLocale(undefined), "en");
});
test("every catalogue has the boundary copy", () => {
  for (const l of PATIENT_LOCALES) {
    const m = JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/patient.json`, import.meta.url), "utf8"));
    for (const k of ["errorTitle", "errorHint", "retry"]) assert.ok(m[k]?.trim(), `${l}.${k}`);
  }
});
test("boundaries never render the error message", () => {
  for (const f of ["error.tsx", "global-error.tsx"]) {
    const src = readFileSync(new URL(`../../app/${f}`, import.meta.url), "utf8");
    assert.doesNotMatch(src, /error\.(message|stack|digest)/, f);
  }
});
