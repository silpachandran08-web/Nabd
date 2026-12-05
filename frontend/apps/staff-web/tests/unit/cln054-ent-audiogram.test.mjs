// CLN-054: audiogram grid draft, validation, request body and chart coordinates.
import { test } from "node:test";
import assert from "node:assert/strict";
const { toDraft, invalidCells, toThresholds, chartSeries, symbol, cellKey } = await import("../../app/lib/entAudiogram.ts");

test("only filled cells are sent, ordered ear, conduction, frequency", () => {
  const d = {
    [cellKey("right", "air", 1000)]: { db: "20", masked: false },
    [cellKey("left", "air", 250)]: { db: "-10", masked: true },
    [cellKey("left", "bone", 500)]: { db: "", masked: false },
  };
  assert.deepEqual(toThresholds(d), [
    { ear: "left", conduction: "air", hz: 250, db: -10, masked: true },
    { ear: "right", conduction: "air", hz: 1000, db: 20, masked: false },
  ]);
});

test("a value outside -10..120 or not a whole number is flagged before saving", () => {
  const d = {
    [cellKey("left", "air", 500)]: { db: "121", masked: false },
    [cellKey("left", "air", 1000)]: { db: "-11", masked: false },
    [cellKey("left", "air", 2000)]: { db: "12.5", masked: false },
    [cellKey("left", "air", 4000)]: { db: "120", masked: false },
    [cellKey("left", "air", 8000)]: { db: "-10", masked: false },
  };
  assert.deepEqual(invalidCells(d).sort(), [cellKey("left", "air", 1000), cellKey("left", "air", 2000), cellKey("left", "air", 500)].sort());
});

test("a saved grid round-trips through the draft", () => {
  const saved = [{ ear: "right", conduction: "bone", hz: 2000, db: 35, masked: true }];
  assert.deepEqual(toThresholds(toDraft(saved)), saved);
});

test("chart points spread by octave and by dB HL, low frequency first", () => {
  const pts = chartSeries([
    { ear: "left", conduction: "air", hz: 8000, db: 120, masked: false },
    { ear: "left", conduction: "air", hz: 250, db: -10, masked: false },
    { ear: "right", conduction: "air", hz: 1000, db: 20, masked: false },
  ], "left", "air");
  assert.equal(pts.length, 2);
  assert.deepEqual([pts[0].x, pts[0].y], [0, 0]);
  assert.deepEqual([pts[1].x, pts[1].y], [1, 1]);
});

test("standard symbols: right air O, left air X, bone < and >, masked forms differ", () => {
  assert.equal(symbol("right", "air", false), "O");
  assert.equal(symbol("left", "air", false), "X");
  assert.equal(symbol("right", "bone", false), "<");
  assert.equal(symbol("left", "bone", false), ">");
  assert.notEqual(symbol("right", "air", true), "O");
  assert.notEqual(symbol("left", "bone", true), ">");
});
