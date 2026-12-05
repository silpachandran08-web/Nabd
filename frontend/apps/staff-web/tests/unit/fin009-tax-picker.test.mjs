import test from "node:test";
import assert from "node:assert/strict";
import { rateError, sacError, step, taxBody } from "../../app/lib/taxPicker.ts";

const p = {
  jurisdiction: "IN",
  questions: [
    { id: "goods", text: "g", answers: [{ label: "Yes", nextQuestion: null, outcome: "goods" }, { label: "No", nextQuestion: "cosmetic", outcome: null }] },
    { id: "cosmetic", text: "c", answers: [{ label: "Yes", nextQuestion: null, outcome: "cosmetic" }, { label: "No", nextQuestion: null, outcome: "exempt" }] },
  ],
  outcomes: [
    { id: "goods", taxCategory: "taxable", gstRate: null, note: "" },
    { id: "cosmetic", taxCategory: "taxable", gstRate: 18, note: "" },
    { id: "exempt", taxCategory: "exempt", gstRate: 0, note: "" },
  ],
};

test("the picker walks questions to an outcome", () => {
  assert.equal(step(p, "goods", 1).question.id, "cosmetic");
  assert.equal(step(p, "cosmetic", 0).outcome.gstRate, 18);
  assert.equal(step(p, "cosmetic", 1).outcome.taxCategory, "exempt");
  assert.equal(step(p, "goods", 5), null);
  assert.equal(step(p, "nope", 0), null);
});

test("SAC/HSN is 4 to 8 digits", () => {
  assert.equal(sacError("999312"), false);
  assert.equal(sacError(" 3004 "), false);
  assert.equal(sacError("123"), true);
  assert.equal(sacError("12345678 9"), true);
  assert.equal(sacError("99a312"), true);
});

test("only a taxable head needs a rate, and only a taxable head sends one", () => {
  assert.equal(rateError("taxable", ""), true);
  assert.equal(rateError("taxable", "0"), true);
  assert.equal(rateError("taxable", "18"), false);
  assert.equal(rateError("exempt", ""), false);
  assert.deepEqual(taxBody("exempt", "999312", "18", false), { taxCategory: "exempt", sacHsn: "999312", taxInclusive: false });
  assert.deepEqual(taxBody("taxable", " 3004", "5", true), { taxCategory: "taxable", sacHsn: "3004", gstRate: 5, taxInclusive: true });
});
