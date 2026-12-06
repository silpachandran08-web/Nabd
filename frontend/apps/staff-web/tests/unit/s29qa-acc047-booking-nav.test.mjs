// S29 QA t3, ACC-047: the owner's booking-page screen must be reachable only by a role the API will serve, and the public page must hold no
// session or phone in storage or URL.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const nav = readFileSync(new URL("../../app/shell/navRegistry.ts", import.meta.url), "utf8");
const screen = readFileSync(new URL("../../app/components/bookingpage/OwnerBookingPage.tsx", import.meta.url), "utf8");
const api = readFileSync(new URL("../../../../../backend/src/main/java/com/nabd/hms/queue/BrandedSiteController.java", import.meta.url), "utf8");
const pageJs = readFileSync(new URL("../../../../../services/patient-access-edge/src/main/resources/public/page.js", import.meta.url), "utf8");
const widgetJs = readFileSync(new URL("../../../../../services/patient-access-edge/src/main/resources/public/widget.js", import.meta.url), "utf8");

test("T3-047-23 the nav entry and the screen gate use the permission the GET /v1/booking-page endpoint needs", () => {
  const getPerm = /@GetMapping\("\/v1\/booking-page"\)\s*@PreAuthorize\("hasAuthority\('([a-z:]+)'\)"\)/.exec(api)[1];
  const navPerm = /id: "bookingpage"[^\n]*perms: \["([a-z:]+)"\]/.exec(nav)[1];
  const gate = /<AccessGate permission="([a-z:]+)" surface="the booking page"/.exec(screen)[1];
  assert.equal(navPerm, getPerm, "a role shown the menu entry must not get a 403 load error");
  assert.equal(gate, getPerm);
});

test("T3-047-24 the public page writes with textContent only and keeps nothing in storage, cookies or the URL", () => {
  assert.doesNotMatch(pageJs, /innerHTML|outerHTML|insertAdjacentHTML|document\.write|eval\(/);
  assert.doesNotMatch(pageJs, /localStorage|sessionStorage|document\.cookie/);
  assert.doesNotMatch(pageJs, /location\.(search|hash|href)\s*=|history\.(push|replace)State/);
  assert.doesNotMatch(pageJs, /\?(phone|code|otp)=/);
});

test("T3-047-24b the widget only builds a same-origin /embed iframe from a validated slug", () => {
  assert.match(widgetJs, /\^\[a-z0-9-\]\{3,40\}\$/);
  assert.match(widgetJs, /new URL\(s\.src\)\.origin \+ "\/public\/v1\/sites\/" \+ slug \+ "\/embed"/);
});
