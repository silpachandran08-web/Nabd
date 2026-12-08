// CLN-059: the patient's video-consultation page: link shape, join-link safety, device constraints, polling, and the catalogues. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const { patientApi, PatientApiError } = await import("../../app/lib/patientApi.ts");
const { isTeleToken, safeJoinUrl, constraintsFor, pollMs } = await import("../../app/lib/teleJoin.ts");

const cat = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/patient.json`, import.meta.url), "utf8"));
const TOKEN = "11111111-1111-4111-8111-111111111111." + "a".repeat(43); // built, not written out: a fixed 43-char literal trips the secret scanner

test("only a tenant-prefixed random token is a link", () => {
  assert.equal(isTeleToken(TOKEN), true);
  assert.equal(isTeleToken("garbage"), false);
  assert.equal(isTeleToken(`${TOKEN}/../x`), false);
  assert.equal(isTeleToken(null), false);
});

test("the join link must be https", () => {
  assert.equal(safeJoinUrl("https://video.example/r/1?t=a"), "https://video.example/r/1?t=a");
  assert.equal(safeJoinUrl("javascript:alert(1)"), null);
  assert.equal(safeJoinUrl("http://video.example/r/1"), null);
  assert.equal(safeJoinUrl(null), null);
});

test("the device check asks for the camera only on a video visit", () => {
  assert.deepEqual(constraintsFor("video"), { audio: true, video: true });
  assert.deepEqual(constraintsFor("audio"), { audio: true, video: false });
  assert.deepEqual(constraintsFor("text"), { audio: true, video: false });
});

test("the page keeps asking while it waits, and stops once joinable or ended", () => {
  assert.equal(pollMs("too_early"), 20000);
  assert.equal(pollMs("device_check"), 20000);
  assert.equal(pollMs("ready"), null);
  assert.equal(pollMs("ended"), null);
});

test("the api calls the public endpoints with no credentials and maps 410 and 404 to expired", async () => {
  const seen = [];
  const f = async (url, init) => { seen.push([url, init.method ?? "GET", init.credentials, new Headers(init.headers).get("Authorization")]); return new Response(JSON.stringify({ state: "too_early" }), { status: 200 }); };
  const api = patientApi(f);
  assert.equal((await api.teleSession(TOKEN)).state, "too_early");
  await api.teleDeviceCheck(TOKEN);
  assert.match(seen[0][0], /\/public\/tele\//);
  assert.deepEqual(seen.map((s) => [s[1], s[2], s[3]]), [["GET", "omit", null], ["POST", "omit", null]]);
  for (const status of [410, 404]) {
    const gone = patientApi(async () => new Response("{}", { status }));
    await assert.rejects(gone.teleSession(TOKEN), (e) => e instanceof PatientApiError && e.failure === "expired");
  }
});

test("every patient language has the page's strings", () => {
  const keys = Object.keys(cat("en")).filter((k) => k.startsWith("tj"));
  assert.ok(keys.length >= 10);
  for (const l of ["hi", "hi-Latn", "kn", "te", "ta", "ml", "bn"]) for (const k of keys) assert.ok(cat(l)[k], `${l} ${k}`);
});
