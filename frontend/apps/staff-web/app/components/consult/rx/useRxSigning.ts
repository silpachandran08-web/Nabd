"use client";

// FEF-030: signing a prescription and recording a warning decision (override), moved out of consult/page.tsx.
import { useTranslations } from "next-intl";
import { useRef, useState } from "react";
import { intentKeys } from "../../../lib/api";
import { deleteDraft } from "../draftStore";
import type { AuthedFetch, Prescription, Problem, RxWarning } from "../shared";
import { dismissKey } from "./alertTier";
import { decisionMatch } from "./interactionWarnings";
import type { RxPad } from "./useRxPad";

export function useRxSigning(authedFetch: AuthedFetch, entryId: string, pad: RxPad, reloadCtx: () => void, setNotice: (n: string | null) => void) {
  const t = useTranslations("consult.useRxSigning");
  const [showSignConfirm, setShowSignConfirm] = useState(false);
  const [signAck, setSignAck] = useState(false);
  const [signing, setSigning] = useState(false);
  const [signError, setSignError] = useState<string | null>(null);
  const [override, setOverride] = useState<{ index: number; warning: RxWarning } | null>(null);
  const [overrideError, setOverrideError] = useState<string | null>(null);
  const keys = useRef(intentKeys()); // one Idempotency-Key per decision; a retry after a timeout reuses it
  // CLN-033: interruptive alerts the doctor closed without a reason. They stay open (sign stays blocked) and come back at Review and sign.
  const [dismissed, setDismissed] = useState<ReadonlySet<string>>(new Set());
  const [deciding, setDeciding] = useState(false);
  const [alertError, setAlertError] = useState<string | null>(null);

  // Step 1 of signing: save (so the server re-checks allergy/pregnancy/controlled rules), then ask
  // the doctor to confirm what is being signed. A save that the server rejects stays on the pad.
  async function reviewAndSign() {
    if (!pad.rxItems.some((i) => i.drugName.trim() !== "")) {
      pad.setRxError(t("addDrug"));
      return;
    }
    const saved = await pad.saveRx();
    if (!saved) return;
    if (saved.items.some((i) => (i.warnings ?? []).some((w) => w.tier === "hard_stop"))) return; // CLN-060: the banner and the line cards say what to remove
    if (saved.items.some((i) => (i.warnings ?? []).some((w) => w.requiresDecision && !w.resolved))) {
      setDismissed(new Set()); // an interruptive alert closed earlier interrupts again
      return; // the warning cards and the "Resolve the warning first" button now show what is open
    }
    setSignAck(false);
    setSignError(null);
    setShowSignConfirm(true);
  }

  async function confirmSignRx() {
    setSigning(true);
    setSignError(null);
    try {
      const res = await authedFetch(`/clinical/prescriptions/${entryId}/sign`, { method: "POST" });
      if (!res) return;
      if (!res.ok) {
        const pr: Problem = await res.json().catch(() => ({ title: "Error", detail: t("signFailed") }));
        setSignError(pr.detail || t("signFailed"));
        // The server re-checks safety at signing (e.g. an allergy recorded since the last save): show its current view.
        const fresh = await authedFetch(`/clinical/prescriptions/${entryId}`);
        if (fresh?.ok) pad.applySaved(await fresh.json() as Prescription);
        return;
      }
      pad.setRxStatus("signed");
      void deleteDraft(entryId, "rx"); // FEF-035
      setShowSignConfirm(false);
      setNotice(t("signed"));
      reloadCtx();
    } catch {
      setSignError(t("unreachable"));
    } finally {
      setSigning(false);
    }
  }

  // CLN-033: one reason, one request. The pad is saved first (the server holds the warnings and the line ids), then the
  // decision endpoint records it; a server without it (404) or a warning without a key falls back to the decision in the PATCH.
  async function decide(index: number, warning: RxWarning, reasonCode: string, note: string): Promise<boolean> {
    const saved = await pad.saveRx();
    if (!saved) return false;
    const item = warning.warningKey ? saved.items.find((i) => i.id && (i.warnings ?? []).some((w) => w.warningKey === warning.warningKey)) : undefined;
    if (item?.id) {
      const body = { warningKey: warning.warningKey, reasonCode, note: note || undefined };
      try {
        const res = await authedFetch(`/clinical/prescriptions/${entryId}/items/${item.id}/decisions`, {
          method: "POST", body: JSON.stringify(body), headers: { "Idempotency-Key": keys.current.get("decide", body) },
        });
        if (res?.ok) {
          keys.current.done("decide");
          const fresh = await authedFetch(`/clinical/prescriptions/${entryId}`);
          if (fresh?.ok) pad.applySaved(await fresh.json() as Prescription);
          return true;
        }
        if (res && res.status !== 404) return false;
      } catch { return false; }
    }
    return (await pad.saveRx({ index, kind: warning.kind, reasonCode, note, matched: decisionMatch(warning) })) !== null;
  }

  async function confirmOverride(reasonCode: string, note: string) {
    if (!override) return;
    setOverrideError(null);
    setDeciding(true);
    const ok = await decide(override.index, override.warning, reasonCode, note);
    setDeciding(false);
    if (!ok) { setOverrideError(t("decisionFailed")); return; }
    setOverride(null);
    setNotice(t("decisionRecorded"));
  }

  /** The one-tap reason of the interruptive modal and of the inline chips. */
  async function pickReason(index: number, warning: RxWarning, reasonCode: string) {
    setAlertError(null);
    setDeciding(true);
    const ok = await decide(index, warning, reasonCode, "");
    setDeciding(false);
    if (!ok) { setAlertError(t("decisionFailed")); return; }
    setNotice(t("decisionRecorded"));
  }

  function dismissAlert(index: number, warning: RxWarning) {
    setAlertError(null);
    setDismissed((d) => new Set(d).add(dismissKey(index, warning)));
  }

  function askOverride(index: number, warning: RxWarning) { setOverrideError(null); setOverride({ index, warning }); }

  return {
    showSignConfirm, signAck, signing, signError, override, overrideError, dismissed, deciding, alertError,
    setShowSignConfirm, setSignAck, setOverride, reviewAndSign, confirmSignRx, confirmOverride, askOverride, pickReason, dismissAlert,
  };
}
export type RxSigning = ReturnType<typeof useRxSigning>;
