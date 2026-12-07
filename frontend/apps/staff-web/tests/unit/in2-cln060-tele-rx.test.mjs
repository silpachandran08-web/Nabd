// CLN-060: tele-Rx hard stops on the Rx pad. Pure helpers plus source gates. TEST DATA ONLY: the drugs and messages are synthetic.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { APP } from "./consultSource.mjs";
import { isHardStop, isInterruptive } from "../../app/components/consult/rx/alertTier.ts";
import { hardStopCount, openWarningCount } from "../../app/components/consult/rx/rxLogic.ts";

const src = (rel) => readFileSync(join(APP, "components/consult", rel), "utf8");
const msgs = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/consult.json", import.meta.url), "utf8"));

const stop = (over = {}) => ({
  kind: "tele_rx", severity: "severe", message: "Not permitted on audio for a first consult (TPG 2020 List A)", matched: "amoxicillin",
  requiresDecision: false, resolved: false, reasonOptions: [], decision: null, tier: "hard_stop", warningKey: "tele_rx:amoxicillin", ...over,
});
const line = (...warnings) => ({ drugName: "Test drug", dosage: "", frequency: "", duration: "", instructions: "", warnings });

test("a hard stop is recognised by its tier, is never interruptive and is not a decision to record", () => {
  assert.equal(isHardStop(stop()), true);
  assert.equal(isHardStop({ tier: "required_decision" }), false);
  assert.equal(isHardStop({ tier: null }), false);
  assert.equal(isInterruptive(stop()), false, "no modal and no reason chips");
  assert.equal(openWarningCount([line(stop())]), 0, "it is not counted as a warning awaiting a decision");
  assert.equal(hardStopCount([line(stop()), line(), line(stop({ matched: "x" }), stop({ tier: "advisory", requiresDecision: false }))]), 2);
});

test("the card has no override, reason or acknowledgement controls and the sign path stops on a hard stop", () => {
  const card = src("RxWarnings.tsx");
  const hard = card.slice(card.indexOf('w.tier === "hard_stop"'), card.indexOf("const open = w.requiresDecision"));
  assert.ok(hard.includes('role="alert"'));
  assert.ok(!/onOverride|onPick|ReasonChips|recordAcknowledgement|overrideWithAClinicalReason/.test(hard), "restricted controls are absent, not disabled");
  assert.match(src("rx/useRxSigning.ts"), /w\.tier === "hard_stop"[\s\S]{0,80}return/, "reviewAndSign returns before the confirm dialog");
  assert.match(src("rx/RxPanel.tsx"), /w\.tier !== "hard_stop"/, "a hard stop is never listed as an advisory to acknowledge at signing");
});

test("the modality is a chip then a select for someone who may edit; the consult type is shown, never chosen", () => {
  const panel = src("rx/RxPanel.tsx");
  assert.match(panel, /can\("clinical:edit"\)/);
  assert.ok(!/chooseTeleConsultType|setConsultType/.test(panel + src("rx/useRxPad.ts")), "the server derives first / follow-up");
  assert.match(src("rx/useRxPad.ts"), /teleModality \? \{ items, teleModality \} : \{ items \}/, "sent only when the doctor chose one (PATCH: absent keeps the recorded value)");
});

test("every new string exists in the consult messages", () => {
  assert.ok(msgs.rxWarnings.teleRxHardStop);
  for (const m of ["video", "audio", "text"]) assert.ok(msgs.rxPanel.teleModality[m]);
  for (const c of ["first", "follow_up"]) assert.ok(msgs.rxPanel.teleConsultType[c]);
  assert.ok(msgs.rxPanel.teleModalityLabel && msgs.rxPanel.teleHardStops.includes("plural"));
  assert.equal(msgs.rxPanel.teleModality.video, "Teleconsultation (video)");
});
