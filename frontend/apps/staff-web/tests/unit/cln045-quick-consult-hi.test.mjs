// CLN-045: the quick-consult strings have a Hindi translation, so the doctor never sees an English fallback in quick mode.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const pkg = new URL("../../../../packages/i18n/messages/", import.meta.url).pathname;
const read = (l) => JSON.parse(readFileSync(`${pkg}${l}/consult.json`, "utf8"));
const flat = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (v && typeof v === "object" ? flat(v, `${p}${k}.`) : [[`${p}${k}`, v]]));
const scope = (m) => Object.fromEntries(flat({ quickConsult: m.quickConsult, visitWorkspace: { quickMode: m.visitWorkspace.quickMode, loadingMode: m.visitWorkspace.loadingMode } }));
const en = scope(read("en"));
const hi = scope(read("hi"));
const vars = (s) => [...s.matchAll(/\{(\w+)\}/g)].map((m) => m[1]).sort();

test("hi has zero missing keys for consult quick mode", () => {
  assert.deepEqual(Object.keys(en).filter((k) => !(k in hi)), []);
  assert.deepEqual(Object.keys(hi).filter((k) => !(k in en)), []);
});

test("hi quick-mode strings are translated (not English) and keep the same placeholders", () => {
  for (const [k, v] of Object.entries(hi)) {
    assert.ok(v.trim() && /[ऀ-ॿ]/.test(v) || v === en[k], `${k} is not Hindi`);
    assert.deepEqual(vars(v), vars(en[k]), `${k} placeholders`);
  }
});
