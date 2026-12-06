// CLN-049: patch-test grid grades and body-map marks. Fakes only.
import { test } from "node:test";
import assert from "node:assert/strict";
import { GRADES, isGrade, markFromTap, nextMarkNumber, offersAllergyRegister, overlayFor, readingsDue } from "../../app/(clinic)/specialty/dermPatchModel.ts";

test("only the story's ICDRG grades are accepted and '++' offers the allergy register", () => {
  assert.deepEqual([...GRADES], ["-", "?+", "+", "++", "+++", "IR"]);
  assert.equal(isGrade("++"), true);
  assert.equal(isGrade("+4"), false);
  assert.equal(offersAllergyRegister("++"), true);
  assert.equal(offersAllergyRegister("+++"), true);
  for (const g of ["-", "?+", "+", "IR"]) assert.equal(offersAllergyRegister(g), false);
});

test("two taps on the back outline give two numbered marks with morphology", () => {
  const a = markFromTap([], "back", 50, 100, 200, 400, " plaque ");
  assert.deepEqual(a, { n: 1, view: "back", x: 0.25, y: 0.25, morphology: "plaque" });
  const b = markFromTap([a], "back", 150, 220, 200, 400, "macule");
  assert.equal(b.n, 2);
  assert.equal(b.x, 0.75);
  assert.equal(markFromTap([a, b], "back", 10, 10, 200, 400, "   "), null, "morphology is required");
});

test("a deleted number is reused and taps outside the outline are clamped", () => {
  const marks = [{ n: 1, view: "front", x: 0, y: 0, morphology: "a" }, { n: 3, view: "front", x: 0, y: 0, morphology: "b" }];
  assert.equal(nextMarkNumber(marks), 2);
  assert.equal(markFromTap([], "front", -5, 900, 200, 400, "x").x, 0);
  assert.equal(markFromTap([], "front", -5, 900, 200, 400, "x").y, 1);
});

test("the previous visit's marks overlay only the same side and only when asked", () => {
  const cur = [{ n: 1, view: "back", x: 0.1, y: 0.1, morphology: "a" }, { n: 2, view: "front", x: 0.1, y: 0.1, morphology: "b" }];
  const prev = [{ n: 1, view: "back", x: 0.2, y: 0.2, morphology: "c" }];
  assert.equal(overlayFor("back", cur, prev, true).previous.length, 1);
  assert.equal(overlayFor("back", cur, prev, false).previous.length, 0);
  assert.equal(overlayFor("front", cur, prev, true).previous.length, 0);
  assert.equal(overlayFor("back", cur, null, true).current.length, 1);
});

test("a reading is due from its clinic date until it is recorded", () => {
  const day = (iso) => iso.slice(0, 10);
  assert.deepEqual(readingsDue("2026-12-02T04:30:00Z", "2026-12-03T04:30:00Z", [], "2026-12-02", day).map((r) => r.hours), [48]);
  assert.deepEqual(readingsDue("2026-12-02T04:30:00Z", "2026-12-03T04:30:00Z", [48], "2026-12-03", day).map((r) => r.hours), [72]);
  assert.deepEqual(readingsDue("2026-12-02T04:30:00Z", "2026-12-03T04:30:00Z", [48, 72], "2026-12-09", day), []);
});
