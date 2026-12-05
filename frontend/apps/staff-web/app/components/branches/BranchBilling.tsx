"use client";
// PLT-025: per-branch invoice settings (India): bill through the group GSTIN or the branch's own. A branch in another state cannot use
// the group GSTIN: the server answers STATE_GSTIN_REQUIRED and this form switches to asking for that state's GSTIN.
import { useState } from "react";
import { useTranslations } from "next-intl";
import Dialog from "../ui/Dialog";
import { ApiError, api, reasonText } from "../../lib/api";
import { billingBody, billingOk, type Branch, type BillingDraft } from "./branches";
import styles from "./branches.module.css";

export default function BranchBilling({ branch, onClose, onSaved }: { branch: Branch; onClose: () => void; onSaved: (name: string) => void }) {
  const t = useTranslations("billing.branches.billing");
  const [d, setD] = useState<BillingDraft>({ taxMode: "group", stateCode: "", gstin: "" });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const set = (patch: Partial<BillingDraft>) => setD((cur) => ({ ...cur, ...patch }));

  async function save() {
    if (busy || !billingOk(d)) return;
    setBusy(true);
    setError(null);
    try {
      await api.put<unknown>(`/organization/branches/${branch.tenantId}/billing-settings`, billingBody(d));
      onSaved(branch.name);
    } catch (e) {
      if (e instanceof ApiError && e.status === 422 && (e.code === "STATE_GSTIN_REQUIRED" || String(e.problem.type ?? "").endsWith("STATE_GSTIN_REQUIRED"))) {
        set({ taxMode: "own" });
        setError(t("stateNeedsOwn"));
      } else setError(reasonText(e, t("failed")));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Dialog title={t("title", { name: branch.name })} onClose={onClose} size="drawer">
      <div className={styles.dialog}>
        <fieldset className={styles.fieldset}>
          <legend>{t("taxMode")}</legend>
          {(["group", "own"] as const).map((m) => (
            <label key={m} className={styles.radio}><input type="radio" name="tax-mode" checked={d.taxMode === m} onChange={() => set({ taxMode: m })} />{t(m)}</label>
          ))}
        </fieldset>
        <label className={styles.field}><span>{t("stateCode")}</span>
          <input className={styles.input} inputMode="numeric" maxLength={2} value={d.stateCode} onChange={(e) => set({ stateCode: e.target.value.replace(/\D/g, "") })} autoComplete="off" /></label>
        {d.taxMode === "own" && (
          <label className={styles.field}><span>{t("gstin")}</span>
            <input className={styles.input} maxLength={15} value={d.gstin} onChange={(e) => set({ gstin: e.target.value.replace(/[^0-9A-Za-z]/g, "") })} autoComplete="off" aria-describedby="gstin-hint" />
            <span id="gstin-hint" className={styles.muted}>{t("gstinHint")}</span></label>
        )}
        {error && <div className={styles.error} role="alert">{error}</div>}
        <div className={styles.actions}>
          <button type="button" className={styles.btnGhost} onClick={onClose}>{t("cancel")}</button>
          <button type="button" className={styles.btn} disabled={busy || !billingOk(d)} onClick={() => void save()}>{busy ? t("saving") : t("save")}</button>
        </div>
      </div>
    </Dialog>
  );
}
