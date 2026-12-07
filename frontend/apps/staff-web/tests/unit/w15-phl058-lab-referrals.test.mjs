// PHL-058 lab referrals: month range, CSV, sharing body, the front-desk consent flag and the wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const m = await import("../../app/lib/labReferrals.ts");
const fd = await import("../../app/lib/labFrontDesk.ts");
const src = (p) => readFileSync(new URL(`../../app/${p}`, import.meta.url), "utf8");
const msgs = (l) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${l}/shell.json`, import.meta.url), "utf8"));

test("monthRange covers the whole month, leap February included", () => {
  assert.deepEqual(m.monthRange("2026-12"), { from: "2026-12-01", to: "2026-12-31" });
  assert.deepEqual(m.monthRange("2028-02"), { from: "2028-02-01", to: "2028-02-29" });
});

test("the CSV lists each doctor with a totals line and neutralises formulas", () => {
  const csv = m.referralsCsv({ from: "", to: "", totalOrders: 3, totalTests: 5, totalRevenue: 1500, rows: [
    { doctorId: "a", name: "=Dr Rao", regNo: "K1", shareReports: true, orders: 2, tests: 3, revenue: 1000 },
    { doctorId: "b", name: 'Dr "B", MD', shareReports: false, orders: 1, tests: 2, revenue: 500.5 },
  ] }).split("\r\n");
  assert.equal(csv[0], "Referring doctor,Registration no,Orders,Tests,Revenue");
  assert.equal(csv[1], "'=Dr Rao,K1,2,3,1000.00");
  assert.equal(csv[2], '"Dr ""B"", MD",,1,2,500.50');
  assert.equal(csv[3], "Total,,3,5,1500.00");
});

test("sharing on needs a contact; blank contacts are left out", () => {
  assert.equal(m.sharingBody(true, " ", ""), null);
  assert.deepEqual(m.sharingBody(true, " a@b.co ", ""), { shareReports: true, email: "a@b.co" });
  assert.deepEqual(m.sharingBody(false, "", ""), { shareReports: false });
});

test("the walk-in body carries the consent only with a referrer", () => {
  const s = { patientId: "p", newPatient: null, referrerId: null, referrerName: "", picks: [{ kind: "test", id: "t", code: "t", name: "t", price: 1, testIds: ["t"] }], method: "cash", reference: "", pay: true };
  assert.equal(fd.walkInBody({ ...s, shareWithReferrer: true }).shareWithReferrer, undefined, "no referrer, no consent flag");
  assert.equal(fd.walkInBody({ ...s, referrerName: "Dr Rao", shareWithReferrer: true }).shareWithReferrer, true);
  assert.equal(fd.walkInBody({ ...s, referrerId: "r1" }).shareWithReferrer, undefined, "off by default");
});

test("the screen is gated on lab:export, in the nav, and worded in en and hi", () => {
  assert.match(src("components/lab/LabReferrals.tsx"), /includes\("lab:export"\)/);
  assert.match(src("shell/navRegistry.ts"), /id: "lab-referrals".*"lab:export"/);
  for (const l of ["en", "hi"]) {
    const x = msgs(l).lab;
    for (const k of ["title", "empty", "noAccess", "exportCsv", "share", "needContact"]) assert.ok(x.referrals[k], `${l} referrals.${k}`);
    assert.ok(x.frontDesk.shareWithReferrer, `${l} shareWithReferrer`);
  }
});
