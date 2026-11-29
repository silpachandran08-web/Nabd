// CLN-033: only severe alerts interrupt; every open alert takes a one-tap reason. Pure view-model tests plus source gates.
// TEST DATA ONLY: every drug, mechanism and source below is synthetic, written for this test; none of it is clinical content.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { APP } from "./consultSource.mjs";
import { dismissKey, isInterruptive, nextInterruptive, reasonForKey, whyLines } from "../../app/components/consult/rx/alertTier.ts";

const pkg = new URL("../../../../packages/i18n/", import.meta.url).pathname;
const read = (p) => JSON.parse(readFileSync(p, "utf8"));
const src = (rel) => readFileSync(join(APP, rel), "utf8");

const reasons = [{ code: "r1", label: "One" }, { code: "r2", label: "Two" }, { code: "r3", label: "Three" }];
const warning = (over = {}) => ({
  kind: "ddi", severity: "contraindicated", message: "m", matched: "alpha + beta", requiresDecision: true, resolved: false, reasonOptions: reasons,
  decision: null, otherDrug: "Test A", mechanism: "TEST DATA mechanism", management: null, source: "SYNTHETIC-TEST-KB", sourceRef: "REF-1",
  tier: "interruptive", warningKey: "ddi:alpha + beta", ...over,
});
const line = (...warnings) => ({ drugName: "Test B", dosage: "", frequency: "", duration: "", instructions: "", warnings });

test("AC1: only an open warning the server tiered interruptive opens the modal", () => {
  assert.equal(isInterruptive(warning()), true);
  assert.equal(isInterruptive(warning({ tier: "required_decision" })), false);
  assert.equal(isInterruptive(warning({ tier: "advisory", requiresDecision: false })), false);
  assert.equal(isInterruptive(warning({ tier: null })), false, "an older server sends no tier: nothing interrupts, the card and the sign block are as before");
  assert.equal(isInterruptive(warning({ resolved: true })), false, "a decided warning no longer interrupts");
});

test("AC1: dismissing without a reason leaves the warning open; the next open one is shown, and nothing else changes", () => {
  const items = [line(), line(warning(), warning({ matched: "gamma + delta", warningKey: "ddi:gamma + delta" }))];
  const first = nextInterruptive(items, new Set());
  assert.equal(first.index, 1);
  assert.equal(first.warning.matched, "alpha + beta");
  const dismissed = new Set([dismissKey(1, first.warning)]);
  assert.equal(nextInterruptive(items, dismissed).warning.matched, "gamma + delta");
  assert.equal(nextInterruptive(items, new Set([...dismissed, dismissKey(1, items[1].warnings[1])])), null);
  assert.equal(items[1].warnings[0].resolved, false, "dismissal records nothing: the warning is still unresolved, so the sign block (requiresDecision && !resolved) holds");
});

test("AC2: a moderate (advisory) warning never opens the modal and carries no required reason", () => {
  const moderate = warning({ severity: "moderate", tier: "advisory", requiresDecision: false, reasonOptions: [] });
  assert.equal(nextInterruptive([line(moderate)], new Set()), null);
});

test("keyboard 1-N picks the Nth reason; other keys pick nothing", () => {
  assert.equal(reasonForKey(reasons, "1").code, "r1");
  assert.equal(reasonForKey(reasons, "3").code, "r3");
  assert.equal(reasonForKey(reasons, "4"), null);
  assert.equal(reasonForKey(reasons, "0"), null);
  assert.equal(reasonForKey(reasons, "a"), null);
  assert.equal(reasonForKey(reasons, "10"), null);
});

test("the modal explains: mechanism, advice and source, each only when the server sent it", () => {
  assert.deepEqual(whyLines(warning()).map((l) => l.id), ["mechanism", "source"]);
  assert.equal(whyLines(warning()).find((l) => l.id === "source").text, "SYNTHETIC-TEST-KB · REF-1");
  assert.deepEqual(whyLines(warning({ mechanism: null, source: null, sourceRef: null })), []);
});

test("source gates: one-tap decision uses the decision endpoint with a kept Idempotency-Key, and falls back to the PATCH decision", () => {
  const signing = src("components/consult/rx/useRxSigning.ts");
  assert.match(signing, /const keys = useRef\(intentKeys\(\)\)/);
  assert.match(signing, /\/items\/\$\{item\.id\}\/decisions/);
  assert.match(signing, /"Idempotency-Key": keys\.current\.get\("decide", body\)/);
  assert.match(signing, /keys\.current\.done\("decide"\)/);
  assert.match(signing, /pad\.saveRx\(\{ index, kind: warning\.kind, reasonCode, note, matched: decisionMatch\(warning\) \}\)/, "decision-in-PATCH stays for one release");
  assert.match(signing, /setDismissed\(new Set\(\)\);[^\n]*\n\s+return;/, "Review and sign brings a dismissed alert back");
});

test("source gates: the modal is mounted once, only for someone who may decide, and chips are on both card kinds", () => {
  const panel = src("components/consult/rx/RxPanel.tsx");
  assert.equal((panel.match(/<InterruptiveAlert /g) ?? []).length, 1);
  assert.match(panel, /!signed && mayDecideRx && !signing\.override && !rxDirty \? nextInterruptive\(rxItems, signing\.dismissed\) : null/);
  assert.match(src("components/consult/RxInteractionWarnings.tsx"), /<ReasonChips /);
  assert.match(src("components/consult/RxWarnings.tsx"), /<ReasonChips /);
  assert.match(src("components/consult/rx/InterruptiveAlert.tsx"), /reasonForKey\(warning\.reasonOptions, e\.key\)/);
});

// shortcut: the consult namespace has no hi / ar catalogue yet (the catalogue test demands a full translation of any file added), so these four strings fall back to English there.
test("the four strings exist in en", () => {
  const block = read(`${pkg}messages/en/consult.json`).rxAlertTier;
  for (const k of ["title", "pickReason", "decideLater", "quickReason"]) assert.ok(block?.[k], k);
  assert.match(block.pickReason, /\{n\}/);
});
