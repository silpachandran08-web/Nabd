import { test } from "vitest";
import assert from "node:assert/strict";
import { formatEmiratesId, normaliseEmiratesId, parseEmiratesCard } from "../src/emiratesId.ts";

test("checksum: right digit accepted, any other rejected; dashes optional", () => {
  assert.equal(normaliseEmiratesId("784-1990-1234567-6"), "784199012345676");
  assert.equal(normaliseEmiratesId("784199012345676"), "784199012345676");
  for (let c = 0; c < 10; c++) assert.equal(normaliseEmiratesId(`78419901234567${c}`) !== null, c === 6);
  assert.equal(normaliseEmiratesId("785199012345676"), null);
  assert.equal(normaliseEmiratesId("78419901234567"), null);
});
test("format for display", () => assert.equal(formatEmiratesId("784199012345676"), "784-1990-1234567-6"));
test("recorded card payload fills Arabic and English names, dob, sex, nationality", () => {
  const payload = JSON.stringify({ idNumber: "784-1990-1234567-6", nameEn: "Sample Person", nameAr: "شخص تجريبي", dob: "1990-05-01", sex: "F", nationality: "ARE" });
  assert.deepEqual(parseEmiratesCard(payload), { idNumber: "784199012345676", name: "Sample Person", nameAr: "شخص تجريبي", dob: "1990-05-01", gender: "female", nationality: "ARE" });
});
test("a card without a valid ID number, or unreadable, gives null", () => {
  assert.equal(parseEmiratesCard(JSON.stringify({ idNumber: "784-1990-1234567-5" })), null);
  assert.equal(parseEmiratesCard("nope"), null);
});
