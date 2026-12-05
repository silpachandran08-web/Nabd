// QA-B FEF-050: every sr-only style rule in the whole staff-web app and packages pins the inline start, stays hidden, and every
// sr-only class name used in markup has a rule behind it.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';

const fe = new URL('../../../../', import.meta.url).pathname; // frontend/
const walk = (d, ext) => readdirSync(d).flatMap((f) => {
  if (f === 'node_modules' || f === '.next' || f === '.turbo') return [];
  const p = join(d, f);
  return statSync(p).isDirectory() ? walk(p, ext) : ext.some((e) => p.endsWith(e)) ? [p] : [];
});
const cssFiles = [...walk(join(fe, 'apps'), ['.css']), ...walk(join(fe, 'packages'), ['.css'])];
const SEL = /(srOnly|sr-only|visuallyHidden|visually-hidden)/;

function rules(file) { // naive but sufficient: selector { body } without nesting
  const src = readFileSync(file, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  return [...src.matchAll(/([^{}]+)\{([^{}]*)\}/g)].map((m) => ({ sel: m[1].trim(), body: m[2] })).filter((r) => SEL.test(r.sel) && !r.sel.startsWith('@'));
}

test('F1/F3/F4: each sr-only rule pins inset-inline-start:0, uses no physical left/right, stays clipped', () => {
  const bad = [];
  let n = 0;
  for (const f of cssFiles) {
    for (const r of rules(f)) {
      n++;
      const where = f.replace(fe, '') + ' :: ' + r.sel;
      if (!/position:\s*absolute/.test(r.body)) continue; // only abs-pos rules widen the document
      if (!/inset-inline-start:\s*0/.test(r.body)) bad.push('no inset-inline-start ' + where);
      if (/(^|[;\s])(left|right)\s*:/.test(r.body)) bad.push('physical left/right ' + where);
      if (!/clip(-path)?:/.test(r.body)) bad.push('not clipped ' + where);
      if (!/(width|inline-size):\s*1px/.test(r.body)) bad.push('not 1px ' + where);
    }
  }
  assert.ok(n >= 9, 'found only ' + n + ' sr-only rules');
  assert.deepEqual(bad, []);
});

test('F2: the global .srOnly exists once in globals.css and is not overridden by a global later rule', () => {
  const g = join(fe, 'apps/staff-web/app/globals.css');
  const r = rules(g).filter((x) => /^\.srOnly$/.test(x.sel));
  assert.equal(r.length, 1);
  assert.match(r[0].body, /inset-inline-start:\s*0/);
  assert.match(r[0].body, /position:\s*absolute/);
});

test('F5: every sr-only class name used in markup has a CSS rule (an undefined class prints its text visibly)', () => {
  const defined = new Set();
  for (const f of cssFiles) for (const r of rules(f)) for (const m of r.sel.matchAll(/\.(srOnly|sr-only|visuallyHidden|visually-hidden)\b/g)) defined.add(m[1]);
  const used = new Map();
  for (const f of [...walk(join(fe, 'apps'), ['.tsx']), ...walk(join(fe, 'packages'), ['.tsx'])]) {
    for (const m of readFileSync(f, 'utf8').matchAll(/className=\{?["'`]([^"'`]*)["'`]/g)) {
      for (const c of m[1].split(/\s+/)) if (/^(sr-only|visually-hidden|visuallyHidden)$/.test(c)) used.set(c, (used.get(c) || []).concat(f.replace(fe, '')));
    }
  }
  const undef = [...used.keys()].filter((c) => !defined.has(c));
  assert.deepEqual(undef.map((c) => c + ' used in ' + [...new Set(used.get(c))].join(', ')), []);
});
