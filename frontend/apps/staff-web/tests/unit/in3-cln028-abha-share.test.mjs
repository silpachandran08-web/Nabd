// CLN-028: the "Shared to ABHA" status on the Rx output card. Pure model only (the screen itself is not run in a browser here).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { abhaShareKey } from "../../app/components/consult/abhaShare.ts";

test("each server state maps to its own message key", () => {
  assert.equal(abhaShareKey("queued"), "abhaShareQueued");
  assert.equal(abhaShareKey("shared"), "abhaShareShared");
  assert.equal(abhaShareKey("not_shared"), "abhaShareNotShared");
});

test("never offered, absent or unknown shows nothing (no claim of sharing)", () => {
  for (const v of [null, undefined, "", "sent", "toString", "__proto__", 1, {}]) assert.equal(abhaShareKey(v), null);
});

test("every key the model returns exists in the English messages", () => {
  const rx = JSON.parse(readFileSync(new URL("../../../../packages/i18n/messages/en/consult.json", import.meta.url), "utf8")).rxPrint;
  for (const k of ["abhaShareQueued", "abhaShareShared", "abhaShareNotShared"]) assert.ok(typeof rx[k] === "string" && rx[k].length > 0, k);
});
