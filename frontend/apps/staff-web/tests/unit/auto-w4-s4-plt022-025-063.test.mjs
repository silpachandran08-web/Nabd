// Wave 4 s4 (R-BRANCH): PLT-022 owner cancel, PLT-025 combined branch numbers + per-branch GSTIN, en/hi parity. Model + wiring.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { RANGES, billingBody, billingOk, cancellable, formatMinor, gstinOk, stateCodeOk, undone } from "../../app/components/branches/branches.ts";

const read = (p) => readFileSync(new URL(p, import.meta.url), "utf8");
const panel = read("../../app/components/branches/BranchesPanel.tsx");
const summary = read("../../app/components/branches/BranchSummary.tsx");
const billing = read("../../app/components/branches/BranchBilling.tsx");
const msgs = (l) => JSON.parse(read(`../../../../packages/i18n/messages/${l}/billing.json`)).branches;
const keys = (o, p = "") => Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? keys(v, `${p}${k}.`) : [`${p}${k}`]));

test("cancel: only a stopped (failed) job can be cancelled; an undone job offers no retry or cancel", () => {
  assert.ok(cancellable({ status: "failed" }));
  for (const s of ["queued", "running", "done", "rolled_back"]) assert.ok(!cancellable({ status: s }), s);
  assert.ok(undone({ status: "rolled_back" }) && !undone({ status: "failed" }));
  assert.match(panel, /api\.post\(`\/owner\/branches\/jobs\/\$\{job\.provisioningJobId\}\/cancel`, \{\}\)/);
  assert.match(panel, /role="alertdialog"/, "cancel asks first");
  assert.match(panel, /\{cancellable\(job\) && canAdd && \(/, "absent for anyone but the owner with setup:edit");
});

test("PLT-025 combined view: three ranges, loading/empty/error states, total row, only for the owner with reports:view and 2+ branches", () => {
  assert.deepEqual([...RANGES], ["today", "d7", "d30"]);
  assert.match(summary, /\/owner\/branches\/summary\?range=\$\{range\}/);
  assert.match(summary, /q\.isPending \? <Skeleton/);
  assert.match(summary, /q\.isError \? <ErrorState/);
  assert.match(summary, /branches\.length === 0 \? <EmptyState/);
  assert.match(summary, /data-testid="summary-total"/);
  assert.match(panel, /const canSummary = mounted && isOwner\(\) && can\("reports:view"\)/);
  assert.match(panel, /\{canSummary && list\.items\.length > 1 && <BranchSummary \/>/);
  assert.ok(!/patient/i.test(summary), "no patient-level field is shown");
});

test("money: minor units to currency; mixed currency falls back to the bare number", () => {
  assert.equal(formatMinor(123450, "INR", "en-IN").replace(/\s/g, ""), "₹1,234.50");
  assert.equal(formatMinor(100000, null, "en"), "1,000");
});

test("PLT-025 GSTIN: the group GSTIN needs only a state; own needs a 15-character GSTIN of that state; body shape matches the server", () => {
  assert.ok(stateCodeOk("29") && !stateCodeOk("2") && !stateCodeOk("2A"));
  assert.ok(gstinOk("29ABCDE1234F1Z5", "29") && !gstinOk("27ABCDE1234F1Z5", "29") && !gstinOk("29ABCDE1234F1Z", "29"));
  assert.ok(billingOk({ taxMode: "group", stateCode: "29", gstin: "" }));
  assert.ok(!billingOk({ taxMode: "own", stateCode: "29", gstin: "" }) && billingOk({ taxMode: "own", stateCode: "29", gstin: " 29abcde1234f1z5 " }));
  assert.deepEqual(billingBody({ taxMode: "group", stateCode: "29", gstin: "x" }), { taxMode: "group", stateCode: "29" });
  assert.deepEqual(billingBody({ taxMode: "own", stateCode: "29", gstin: " 29abcde1234f1z5 " }), { taxMode: "own", stateCode: "29", gstin: "29ABCDE1234F1Z5" });
  assert.match(billing, /api\.put<unknown>\(`\/organization\/branches\/\$\{branch\.tenantId\}\/billing-settings`/);
  assert.match(billing, /STATE_GSTIN_REQUIRED/, "a branch in another state is asked for that state's GSTIN");
  assert.match(panel, /canAdd && b\.region === "IN" && <button/, "India only, owner only");
});

test("en and hi have the same branches keys", () => {
  assert.deepEqual(keys(msgs("hi")).sort(), keys(msgs("en")).sort());
  for (const k of ["cancelJob", "summary.title", "summary.range.d30", "billing.save"]) assert.ok(keys(msgs("en")).includes(k), k);
});
