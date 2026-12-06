// COM-051: ready replies for a WhatsApp privacy request exist for every type in both languages and carry the case reference.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { readyReplies } from "../../app/(clinic)/compliance/privacyRules.ts";

const msgs = (loc) => JSON.parse(readFileSync(new URL(`../../../../packages/i18n/messages/${loc}/common.json`, import.meta.url), "utf8")).privacyRequests;

test("every type has replies, each present in en and hi with the {ref} placeholder", () => {
  for (const type of ["access", "correction", "erasure"]) {
    const keys = readyReplies(type);
    assert.ok(keys.length >= 2, type);
    for (const loc of ["en", "hi"]) for (const k of keys) {
      const text = msgs(loc).replies[type][k];
      assert.ok(text && text.includes("{ref}"), `${loc}.${type}.${k}`);
    }
  }
  assert.ok(msgs("en").patientWrote && msgs("hi").patientWrote && msgs("hi").replies.title);
});
