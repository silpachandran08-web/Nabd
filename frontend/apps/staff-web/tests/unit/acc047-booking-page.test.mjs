// ACC-047: the owner form rules and the request built from it.
import { test } from "node:test";
import assert from "node:assert/strict";
const { formProblem, toRequest, parseOrigins, fromSite, embedSnippet } = await import("../../app/lib/bookingPage.ts");

const ok = () => ({ slug: "sunrise-clinic", customDomain: "", logoUrl: "", theme: {}, introText: "", doctorsShown: ["d1"], languages: ["en"], origins: "", published: true });

test("a valid form has no problem", () => assert.equal(formProblem(ok()), null));

test("each rule names its problem", () => {
  assert.equal(formProblem({ ...ok(), slug: "Bad Slug" }), "slug");
  assert.equal(formProblem({ ...ok(), customDomain: "not a host" }), "domain");
  assert.equal(formProblem({ ...ok(), logoUrl: "http://x.example/l.png" }), "logo");
  assert.equal(formProblem({ ...ok(), theme: { primary: "red" } }), "colour");
  assert.equal(formProblem({ ...ok(), origins: "https://*.example.com" }), "origins");
  assert.equal(formProblem({ ...ok(), origins: "https://a.example/path" }), "origins");
  assert.equal(formProblem({ ...ok(), languages: [] }), "languages");
  assert.equal(formProblem({ ...ok(), doctorsShown: [] }), "noDoctors");
  assert.equal(formProblem({ ...ok(), doctorsShown: [], published: false }), null, "a draft may have no doctors yet");
});

test("origins split on lines and commas; the request drops empty fields", () => {
  assert.deepEqual(parseOrigins("https://a.example\nhttps://b.example:8443, https://c.example"), ["https://a.example", "https://b.example:8443", "https://c.example"]);
  const r = toRequest({ ...ok(), theme: { primary: "#112233", accent: "" }, origins: "https://a.example" });
  assert.deepEqual(r.theme, { primary: "#112233" });
  assert.equal(r.customDomain, null);
  assert.deepEqual(r.allowedEmbedOrigins, ["https://a.example"]);
});

test("a server site round-trips through the form and the snippet uses the widget's attribute", () => {
  const f = fromSite({ slug: "s-one", customDomain: null, logoUrl: null, theme: {}, introText: null, doctorsShown: ["d1"], languages: ["en", "hi"], allowedEmbedOrigins: ["https://a.example"], published: true });
  assert.equal(f.origins, "https://a.example");
  assert.match(embedSnippet("https://h.example", "s-one"), /data-site="s-one"/);
});
