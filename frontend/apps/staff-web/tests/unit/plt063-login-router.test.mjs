// PLT-063 (ADR-09) AC1/AC2: the global sign-in's identifier step. A registered identifier redirects to its regional host; an unknown
// one (same answer shape) asks for a country; the answer cannot carry anything but a host name into window.location.
import { test } from "node:test";
import assert from "node:assert/strict";
import { routeTarget, hostUrl } from "../../app/lib/loginRouter.ts";
import { initialLogin, loginReducer } from "../../app/(auth)/login/loginMachine.ts";

const REGIONS = [{ code: "IN", host: "in.nabd.health" }, { code: "AE", host: "ae.nabd.health" }];
const here = { host: "app.nabd.health", protocol: "https:" };

test("a known identifier redirects to its regional sign-in page", () => {
  assert.deepEqual(routeTarget({ regionHost: "in.nabd.health", regions: REGIONS }, here), { kind: "redirect", url: "https://in.nabd.health/login" });
});

test("on the regional host already, sign-in simply continues here", () => {
  assert.deepEqual(routeTarget({ regionHost: "IN.nabd.health", regions: REGIONS }, { host: "in.nabd.health", protocol: "https:" }), { kind: "here" });
});

test("an unknown identifier asks the user to choose a country", () => {
  assert.deepEqual(routeTarget({ regionHost: null, regions: REGIONS }, here), { kind: "choose", regions: REGIONS });
});

test("a host that is not a plain host name is never navigated to", () => {
  for (const bad of ["evil.com/phish", "https://evil.com", "a.b@evil.com", "javascript:alert(1)", "evil.com#x", ""]) {
    assert.equal(hostUrl(bad, "https:"), null, bad);
    assert.equal(routeTarget({ regionHost: bad, regions: [{ code: "XX", host: bad }] }, here).kind, "choose", bad);
    assert.deepEqual(routeTarget({ regionHost: bad, regions: [{ code: "XX", host: bad }] }, here).regions, [], bad);
  }
  assert.equal(hostUrl("localhost:3000", "http:"), "http://localhost:3000/login");
});

test("the reducer: the router answer opens the country list, Back returns to the identifier step", () => {
  let s = loginReducer({ ...initialLogin, view: "identifier" }, { type: "field", name: "identifier", value: "a@b.test" });
  assert.equal(s.identifier, "a@b.test");
  s = loginReducer(s, { type: "regions", regions: REGIONS });
  assert.equal(s.view, "regionPick");
  assert.deepEqual(s.regions, REGIONS);
  assert.equal(loginReducer(s, { type: "open", view: "identifier" }).view, "identifier");
});
