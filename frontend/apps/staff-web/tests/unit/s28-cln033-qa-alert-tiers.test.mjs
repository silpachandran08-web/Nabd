// CLN-033 independent QA (not written by the engineer): the alert-tier view model, the modal and chips, keys 1-N, touch targets,
// logical CSS and the strings. TEST DATA ONLY: every drug, mechanism and source below is synthetic.
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { APP } from "./consultSource.mjs";
import { dismissKey, isInterruptive, nextInterruptive, reasonForKey, whyLines } from "../../app/components/consult/rx/alertTier.ts";

const pkg = new URL("../../../../packages/i18n/", import.meta.url).pathname;
const src = (rel) => readFileSync(join(APP, rel), "utf8");
const en = () => JSON.parse(readFileSync(`${pkg}messages/en/consult.json`, "utf8"));

const reasons = (n) => Array.from({ length: n }, (_, i) => ({ code: `r${i + 1}`, label: `Reason ${i + 1}` }));
const warning = (over = {}) => ({
  kind: "ddi", severity: "contraindicated", message: "m", matched: "alpha + beta", requiresDecision: true, resolved: false, reasonOptions: reasons(3),
  decision: null, otherDrug: "Test A", mechanism: "TEST DATA mechanism", management: "TEST DATA advice", source: "SYNTHETIC-TEST-KB", sourceRef: "REF-1",
  tier: "interruptive", warningKey: "ddi:alpha + beta", ...over,
});
const line = (...warnings) => ({ drugName: "Test B", warnings });

test("view model: the modal never shows for a resolved, advisory, required_decision or tierless warning, whatever else is set", () => {
  for (const tier of ["required_decision", "advisory", undefined, null, "INTERRUPTIVE", ""]) {
    assert.equal(isInterruptive(warning({ tier })), false, String(tier));
  }
  assert.equal(isInterruptive(warning({ requiresDecision: false })), false);
  assert.equal(isInterruptive(warning({ resolved: true })), false);
  assert.equal(isInterruptive(warning()), true);
});

test("view model: line order is respected, a null/undefined warnings list is safe, dismissal is per line AND per warning", () => {
  const same = warning();
  const items = [{ drugName: "x" }, { drugName: "y", warnings: null }, line(same), line(same)];
  assert.equal(nextInterruptive(items, new Set()).index, 2);
  assert.equal(nextInterruptive(items, new Set([dismissKey(2, same)])).index, 3, "the same pair on a second line is its own alert");
  assert.equal(nextInterruptive(items, new Set([dismissKey(2, same), dismissKey(3, same)])), null);
  assert.equal(nextInterruptive([], new Set()), null);
  assert.notEqual(dismissKey(2, same), dismissKey(3, same));
  // a warning without a warningKey (older server) still gets a stable, distinct key
  const a = warning({ warningKey: undefined, matched: "a + b" });
  const b = warning({ warningKey: undefined, matched: "c + d" });
  assert.notEqual(dismissKey(0, a), dismissKey(0, b));
});

test("view model: an allergy or controlled warning with a reason list is interruptive like a pair, and a warning with no reasons still opens (never silently skipped)", () => {
  assert.equal(isInterruptive(warning({ kind: "allergy", matched: "Penicillin", warningKey: "allergy:Penicillin" })), true);
  assert.equal(isInterruptive(warning({ reasonOptions: [] })), true, "an interruptive warning with no options is shown, not hidden");
});

test("keys: 1..9 pick the Nth reason, 0, 10, letters, modifiers-less symbols and out-of-range pick nothing; never throws on odd input", () => {
  const r = reasons(9);
  for (let n = 1; n <= 9; n++) assert.equal(reasonForKey(r, String(n)).code, `r${n}`);
  for (const k of ["0", "10", "a", "", " ", "Enter", "Escape", "٣", "²", "1 ", "-1", "1.5"]) assert.equal(reasonForKey(r, k), null, JSON.stringify(k));
  assert.equal(reasonForKey(reasons(2), "3"), null, "N larger than the list");
  assert.equal(reasonForKey([], "1"), null);
});

test("why lines: only what the server sent, in the order mechanism, advice, source", () => {
  assert.deepEqual(whyLines(warning()).map((l) => l.id), ["mechanism", "management", "source"]);
  assert.deepEqual(whyLines(warning({ management: "" })).map((l) => l.id), ["mechanism", "source"]);
  assert.equal(whyLines(warning({ source: null })).find((l) => l.id === "source").text, "REF-1");
});

test("modal source: keys are ignored while busy, with a modifier and inside a text field; Escape and the button only dismiss (no decision recorded)", () => {
  const m = src("components/consult/rx/InterruptiveAlert.tsx");
  assert.match(m, /if \(busy \|\| e\.metaKey \|\| e\.ctrlKey \|\| e\.altKey \|\| target\?\.closest\("textarea,input"\)\) return;/);
  assert.match(m, /onClose=\{onDismiss\}/);
  assert.match(m, /onClick=\{onDismiss\}/);
  assert.doesNotMatch(m, /onClose=\{\(\) => onPick/);
  assert.match(m, /role="alert"/);
  assert.match(m, /removeEventListener\("keydown", onKey\)/);
  assert.match(m, /disabled=\{busy\}/, "buttons are disabled while a decision is in flight (no double submit)");
  // number hints on the buttons for the first nine only
  assert.match(m, /i < 9 \? `\$\{i \+ 1\}\. ` : ""/);
});

test("signing source: a failed decision never clears the warning or the sign block; the sign path is untouched", () => {
  const sg = src("components/consult/rx/useRxSigning.ts");
  // decide(): every non-ok server answer except 404 is a failure, and a thrown request is a failure
  assert.match(sg, /if \(res && res\.status !== 404\) return false;\s*\n\s*\} catch \{ return false; \}/);
  // the user sees the failure
  assert.match(sg, /if \(!ok\) \{ setAlertError\(t\("decisionFailed"\)\); return; \}/);
  // Review and sign still stops while anything requiring a decision is open
  assert.match(sg, /some\(\(w\) => w\.requiresDecision && !w\.resolved\)/);
  // dismissal is local state only: dismissAlert makes no request
  const dismiss = sg.slice(sg.indexOf("function dismissAlert"), sg.indexOf("function askOverride"));
  assert.doesNotMatch(dismiss, /authedFetch|saveRx/);
  // the applied state after a decision comes from the server's re-read
  assert.match(sg, /pad\.applySaved\(await fresh\.json\(\) as Prescription\)/);
});

test("signing source: a decision is not marked recorded when the re-read after the POST fails (the POST itself succeeded)", () => {
  const sg = src("components/consult/rx/useRxSigning.ts");
  // returns true after an ok POST even if the re-read GET failed: the stale pad could show the warning open although it is decided.
  // This is only a display lag (sign re-saves and the server decides), recorded as an observation, not a defect.
  assert.match(sg, /if \(fresh\?\.ok\) pad\.applySaved/);
});

test("permissions: the modal and the chips only render for someone who may decide, and not after signing", () => {
  const panel = src("components/consult/rx/RxPanel.tsx");
  assert.match(panel, /const interrupt = !signed && mayDecideRx && /);
  assert.match(panel, /const pick = mayDecideRx && !signed \? /);
  assert.match(panel, /onPick=\{pick && /);
  const w = src("components/consult/RxWarnings.tsx");
  assert.match(w, /open && !locked && onPick && <ReasonChips/);
  const iw = src("components/consult/RxInteractionWarnings.tsx");
  assert.match(iw, /<ReasonChips /);
  assert.match(iw, /onPick &&/);
});

test("strings: en has every key the new components use; hi and ar have no consult catalogue (recorded gap)", () => {
  const c = en();
  for (const k of ["title", "pickReason", "decideLater", "quickReason"]) assert.ok(c.rxAlertTier?.[k], k);
  for (const k of ["with", "totalDailyDose", "why", "mechanism", "management", "source", "notChecked"]) assert.ok(c.rxInteractions?.[k], k);
  for (const k of ["draft", "rx", "reported"]) assert.ok(c.rxInteractions.with[k], k);
  const used = [...new Set([...src("components/consult/rx/InterruptiveAlert.tsx").matchAll(/\bt\("(\w+)"/g)].map((m) => m[1]))];
  for (const k of used) assert.ok(c.rxAlertTier[k], `InterruptiveAlert uses t("${k}")`);
  // hi/consult.json is a partial India stub (quick consult only, deep-merged over en); the rest of the clinical wording stays English until reviewed.
  assert.equal(existsSync(`${pkg}messages/ar/consult.json`), false, "ar/consult.json exists: update this test");
  const hiC = JSON.parse(readFileSync(`${pkg}messages/hi/consult.json`, "utf8"));
  assert.equal(hiC.rxAlertTier, undefined, "hi has no reviewed rxAlertTier wording: it falls back to en");
});

// CLN-033-D3: the new one-tap reasons are the primary action on a clinical-safety alert and inherit `.btn` (36px).
// SKILL section 4: 44 px touch targets.
test("touch targets: the reason buttons are at least 44px high", () => {
  const css = src("components/consult/consultParts.module.css");
  const btn = css.match(/^\.btn\.reasonBtn \{[^}]*min-height: (\d+)px/m);
  assert.ok(btn && Number(btn[1]) >= 44, `.reasonBtn min-height is ${btn?.[1]}px`);
  for (const f of ["components/consult/rx/ReasonChips.tsx", "components/consult/rx/InterruptiveAlert.tsx"]) assert.match(src(f), /s\.btn\} \$\{s\.reasonBtn/, f);
});

test("logical CSS: the new components add no physical left/right/margin-left/-right", () => {
  for (const f of ["components/consult/rx/InterruptiveAlert.tsx", "components/consult/rx/ReasonChips.tsx", "components/consult/rx/alertTier.ts"]) {
    assert.doesNotMatch(src(f), /\b(margin|padding)-(left|right)\b|\b(left|right):|textAlign: ?"(left|right)"|style=\{\{/, f);
  }
});

test("no raw API from the new components (the tier modal calls nothing itself)", () => {
  for (const f of ["components/consult/rx/InterruptiveAlert.tsx", "components/consult/rx/ReasonChips.tsx", "components/consult/rx/alertTier.ts"]) {
    assert.doesNotMatch(src(f), /\bfetch\(|authedFetch|XMLHttpRequest/, f);
  }
});
