// PHL-049: the public lab report verify page's call and code check, and its strings in every language. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { patientApi, PatientApiError } = await import("../../app/lib/patientApi.ts");
const { isLabCode } = await import("../../app/lib/labVerify.ts");

const cat = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/patient.json`, import.meta.url), "utf8"));
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const CODE = "0123456789abcdef0123456789abcdef";
function fake(status, body) {
  const calls = [];
  const f = async (url, init) => { calls.push({ url, init }); return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } }); };
  return { api: patientApi(f), calls };
}

test("only 32 lower-case hex characters are looked up", () => {
  assert.equal(isLabCode(CODE), true);
  for (const bad of ["", "abc", CODE.toUpperCase(), CODE + "0", "<script>", null, undefined]) assert.equal(isLabCode(bad), false, String(bad));
});

test("verify is a public call on the code path; 404 and 429 read as their own cases", async () => {
  const body = { clinicName: "Clinic", version: 2, superseded: false, latestVersion: 2, issuedAt: "2026-12-01T05:00:00Z", pdfSha256: "ab" };
  const { api, calls } = fake(200, body);
  assert.deepEqual(await api.labVerify(CODE), body);
  assert.match(calls[0].url, new RegExp(`/public/lab/verify/${CODE}$`));
  assert.equal(calls[0].init.credentials, "omit");
  assert.equal(new Headers(calls[0].init.headers).get("Authorization"), null);
  await assert.rejects(fake(404, { code: "UNKNOWN_CODE" }).api.labVerify(CODE), (e) => e instanceof PatientApiError && e.failure !== "network");
  await assert.rejects(fake(429, {}).api.labVerify(CODE), (e) => e.failure === "too_many");
});

test("the page shows the clinic, version and fingerprint only, with the superseded warning and the unknown state", () => {
  const view = src("components/LabVerifyView.tsx");
  for (const k of ["lvGenuine", "lvSuperseded", "lvUnknownTitle", "lvPrivacy", "lvHash"]) assert.match(view, new RegExp(k));
  assert.doesNotMatch(view, /patientName|results|orderId/);
  assert.match(src("lab/verify/[code]/page.tsx"), /isLabCode\(code\) \? code : null/);
});

test("every language has the lab verify keys", () => {
  const keys = Object.keys(cat("en")).filter((k) => k.startsWith("lv"));
  assert.equal(keys.length, 11);
  for (const l of ["hi", "kn", "te"]) for (const k of keys) assert.ok(cat(l)[k], `${l}.${k}`);
  assert.match(cat("en").lvSuperseded, /\{n\}/);
  assert.match(cat("en").lvGenuine, /\{clinic\}/);
});
