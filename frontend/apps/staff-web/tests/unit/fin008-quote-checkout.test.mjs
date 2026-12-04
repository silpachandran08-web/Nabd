import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

// FIN-008 / FEF-037: the checkout previews show the server's quote; no client tax or rounding maths is left.
for (const file of ["app/(clinic)/checkout/[queueEntryId]/page.tsx", "app/(clinic)/checkout/otc/page.tsx"]) {
  test(`${file} shows the server quote`, () => {
    const src = readFileSync(new URL(`../../${file}`, import.meta.url), "utf8");
    assert.match(src, /useQuote\(/);
    assert.doesNotMatch(src, /round2\(/);
    assert.doesNotMatch(src, /taxRatePercent\) \/ 100/);
    assert.doesNotMatch(src, /Math\.round\(rawTotal\)/);
  });
}

test("the quote hook calls POST /billing/quotes", () => {
  const src = readFileSync(new URL("../../app/lib/quote.ts", import.meta.url), "utf8");
  assert.match(src, /api\.post<Quote>\("\/billing\/quotes"/);
});
