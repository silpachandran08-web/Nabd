// FEF-050 criterion 2 (J5 phone 375, J8 tablet 768): an absolutely positioned .srOnly inside a scrolling wrapper
// (consult step rail, nursing table header) keeps its scrolled-out static x and widens the document. Every .srOnly pins the inline start.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';

const root = new URL('../../app/', import.meta.url).pathname;
const css = (d) => readdirSync(d).flatMap((f) => { const p = join(d, f); return statSync(p).isDirectory() ? css(p) : p.endsWith('.css') ? [p] : []; });

test('every .srOnly rule sets inset-inline-start: 0', () => {
  const bad = [];
  for (const f of css(root)) {
    for (const m of readFileSync(f, 'utf8').matchAll(/(^|\n)\.srOnly\s*\{[^}]*\}/g)) if (!/inset-inline-start:\s*0/.test(m[0])) bad.push(f.replace(root, ''));
  }
  assert.deepEqual(bad, []);
});
