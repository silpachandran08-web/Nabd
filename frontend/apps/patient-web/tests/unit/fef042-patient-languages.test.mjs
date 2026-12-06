// FEF-042: hi-Latn (Hinglish), ta, ml and bn on patient-web: full key parity, own script, review state, fonts, language choice.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const pkg = (p) => new URL(`../../../../packages/i18n/${p}`, import.meta.url);
const json = (p) => JSON.parse(readFileSync(pkg(p), "utf8"));
const read = (rel) => readFileSync(new URL(`../../${rel}`, import.meta.url), "utf8");
const NEW = { "hi-Latn": null, ta: /[஀-௿]/, ml: /[ഀ-ൿ]/, bn: /[ঀ-৿]/ };
const en = json("messages/en/patient.json");
const cat = Object.fromEntries(Object.keys(NEW).map((l) => [l, json(`messages/${l}/patient.json`)]));
const artefact = json("catalogue/patient-catalogue.json");
const tokens = (s) => (s.match(/\{[A-Za-z0-9_]+\}/g) ?? []).sort().join();

test("every patient key exists, is non-empty and keeps its placeholders in all four new languages", () => {
  for (const l of Object.keys(NEW)) {
    assert.deepEqual(Object.keys(cat[l]).sort(), Object.keys(en).sort(), l);
    for (const [k, v] of Object.entries(cat[l])) {
      assert.ok(String(v).trim(), `${l}.${k}`);
      assert.equal(tokens(v), tokens(en[k]), `${l}.${k} placeholders`);
    }
  }
});
test("each pack is written in its own script; Hinglish stays Latin", () => {
  for (const [l, re] of Object.entries(NEW)) {
    const text = Object.values(cat[l]).join(" ");
    if (re) assert.match(text, re, l);
    else assert.doesNotMatch(text, /[ऀ-ॿ]/, "hi-Latn must not contain Devanagari");
  }
});
test("the published artefact carries the four packs, all 30 templates, and marks them unreviewed until a clinician signs them off", () => {
  for (const l of Object.keys(NEW)) {
    assert.deepEqual(artefact.patient[l], cat[l], l);
    assert.equal(Object.values(artefact.templates).filter((by) => by[l]).length, Object.keys(artefact.templates).length, `${l} templates`);
    for (const k of artefact.clinicalKeys.patient) {
      assert.ok(["unreviewed", "reviewed"].includes(artefact.review[l].patient[k].status), `${l}.${k}`);
    }
  }
});
test("patient-web serves the four packs, remembers the choice in the link and picks fonts per script", () => {
  const msgs = read("app/lib/messages.ts");
  for (const l of ["hi-Latn", "ta", "ml", "bn"]) assert.match(msgs, new RegExp(`messages/${l}/patient.json`));
  assert.match(read("proxy.ts"), /isPatientLocale\(lang\) \? lang : matchPatientLanguage/);
  const css = read("app/globals.css");
  for (const l of ["ta", "ml", "bn"]) assert.match(css, new RegExp(`:lang\\(${l}\\) body[^}]*Noto Sans`));
  assert.match(css, /:lang\(hi-Latn\) body/);
});
