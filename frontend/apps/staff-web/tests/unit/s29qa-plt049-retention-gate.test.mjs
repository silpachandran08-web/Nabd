// S29 QA t3, PLT-049: the retention screen sits behind compliance:view, holds no write control, and shows no hold reason text.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const page = readFileSync(new URL("../../app/(clinic)/compliance/page.tsx", import.meta.url), "utf8");
const panel = readFileSync(new URL("../../app/(clinic)/compliance/RetentionPanel.tsx", import.meta.url), "utf8");
const nav = readFileSync(new URL("../../app/shell/navRegistry.ts", import.meta.url), "utf8");

test("T3-049-14 the compliance page mounts only for compliance:view (absent, not disabled)", () => {
  assert.match(page, /<AccessGate permission="compliance:view"/);
  assert.match(nav, /id: "privacy", href: "\/compliance"[^\n]*perms: \["compliance:view"\]/);
});

test("T3-049-14b the retention panel is read only: no write call and no place/release control", () => {
  assert.doesNotMatch(panel, /api\.(post|put|patch|delete)\(/);
  assert.doesNotMatch(panel, /legal-holds\/[^"`]*release/);
});

test("T3-049-14c the panel never renders a free-text hold reason (may carry PHI)", () => {
  assert.doesNotMatch(panel, /\.reason\b/);
});
