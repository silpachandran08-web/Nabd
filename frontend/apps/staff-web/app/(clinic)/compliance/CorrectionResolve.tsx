"use client";

import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./compliance.module.css";
import Dialog from "../../components/ui/Dialog";
import { ErrorState, Skeleton } from "../../components/ui/StateViews";
import { api, ApiError, intentKeys } from "../../lib/api";
import { can } from "../../lib/permissions";
import { canSubmitCorrection, correctionChanges, correctionProblem, type CorrectionFields, type DsrItem } from "./privacyRules";

type Patient = { name: string; dob: string; gender: string; address?: string | null };
const FIELDS = ["name", "dob", "gender", "address"] as const;

// IDC-022 (prototype 'owner.privacy', correction diff view): the desk compares the record with the corrected values, confirms the ID was
// checked and applies, or refuses with a reason the patient is given. Clinical corrections are not applied here (they go to a clinician).
export default function CorrectionResolve({ item, onClose, onChanged }: { item: DsrItem; onClose: () => void; onChanged: () => void }) {
  const t = useTranslations("common.privacyRequests.correction");
  const keys = useRef(intentKeys());
  const [current, setCurrent] = useState<CorrectionFields | null>(null);
  const [edited, setEdited] = useState<CorrectionFields | null>(null);
  const [loadError, setLoadError] = useState(false);
  const [mode, setMode] = useState<"apply" | "refuse">("apply");
  const [idChecked, setIdChecked] = useState(false);
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    api.get<Patient>(`/patients/${item.patientId}`).then((p) => {
      if (!live) return;
      const c = { name: p.name, dob: p.dob, gender: p.gender, address: p.address ?? "" };
      setCurrent(c);
      setEdited(c);
    }).catch(() => { if (live) setLoadError(true); });
    return () => { live = false; };
  }, [item.patientId]);

  const changes = current && edited ? correctionChanges(current, edited) : {};

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setProblem(null);
    const body = mode === "apply" ? { action: "apply", idChecked, changes } : { action: "refuse", reason: reason.trim() };
    try {
      await api.post(`/privacy/requests/${item.requestId}/decision`, body, { idempotencyKey: keys.current.get(mode, { id: item.requestId }) });
      keys.current.done(mode);
      onChanged();
      onClose();
    } catch (err) {
      setProblem(t(`problem.${correctionProblem(err instanceof ApiError ? err.status : 0, err instanceof ApiError ? err.code : null)}`));
      if (err instanceof ApiError && err.status >= 400 && err.status < 500) keys.current.done(mode);
    } finally { setBusy(false); }
  }

  return (
    <Dialog title={t("title", { name: item.patientName })} onClose={onClose} size="lg">
      {loadError ? <ErrorState message={t("loadError")} onRetry={() => { setLoadError(false); onClose(); }} />
        : !current || !edited ? <Skeleton rows={4} label={t("loading")} />
        : !can("patients:edit") ? <p className={styles.muted}>{t("noAccess")}</p>
        : (
          <form onSubmit={submit}>
            <p className={styles.muted}>{t("intro")}</p>
            <div className={styles.actions} role="group" aria-label={t("title", { name: item.patientName })}>
              {(["apply", "refuse"] as const).map((m) => (
                <button key={m} type="button" className={mode === m ? styles.primary : styles.secondary} aria-pressed={mode === m} onClick={() => setMode(m)}>{t(`mode.${m}`)}</button>
              ))}
            </div>
            {mode === "apply" ? (
              <>
                {FIELDS.map((k) => (
                  <div key={k}>
                    <label htmlFor={`co-${k}`} className={styles.muted}>{t(`field.${k}`)}</label>
                    <input id={`co-${k}`} className={styles.input} type={k === "dob" ? "date" : "text"} value={edited[k]} onChange={(e) => setEdited({ ...edited, [k]: e.target.value })} />
                    {k in changes && <div className={styles.muted} data-testid="correction-diff">{t("was", { value: current[k] || "-" })}</div>}
                  </div>
                ))}
                <label className={styles.muted}><input type="checkbox" checked={idChecked} onChange={(e) => setIdChecked(e.target.checked)} /> {t("idChecked")}</label>
              </>
            ) : (
              <>
                <label htmlFor="co-reason" className={styles.muted}>{t("reasonLabel")}</label>
                <textarea id="co-reason" className={styles.textarea} maxLength={1000} value={reason} onChange={(e) => setReason(e.target.value)} />
              </>
            )}
            {problem && <div role="alert" className={styles.muted}>{problem}</div>}
            <div className={styles.actions}>
              <button type="submit" className={styles.primary} disabled={busy || !canSubmitCorrection(mode, changes, idChecked, reason)}>{busy ? t("saving") : t(`submit.${mode}`)}</button>
            </div>
          </form>
        )}
    </Dialog>
  );
}
