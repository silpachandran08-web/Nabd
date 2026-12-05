"use client";

// IDC-028: the sensitivity label of one allergy. The chip shows what the server applied; "Mark sensitive" (absent without
// clinical:edit) opens a dialog to add categories or, by clearing them all, to unmark. Labels set by the department or a
// diagnosis code stay whatever is sent. POST /clinical/allergies/{id}/sensitivity.
import { useState } from "react";
import { useTranslations } from "next-intl";
import Dialog from "../../../components/ui/Dialog";
import StatusPill from "../../../components/ui/StatusPill";
import { api, ApiError } from "../../../lib/api";
import { knownLabels, markRequest, SENSITIVITY_CATEGORIES, toggleCategory, type SensitivityCategory } from "../../../lib/sensitivity";
import styles from "../patients.module.css";

export default function AllergySensitivity({ allergyId, labels, canMark, onChanged }: {
  allergyId: string; labels: unknown; canMark: boolean; onChanged: () => void;
}) {
  const t = useTranslations("consult.sensitivity");
  const current = knownLabels(labels);
  const [open, setOpen] = useState(false);
  const [selected, setSelected] = useState<SensitivityCategory[]>([]);
  const [reason, setReason] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit() {
    const req = markRequest(selected, reason, current);
    if (!req.ok) return setError(t(req.error));
    setSaving(true);
    setError(null);
    try {
      await api.post(`/clinical/allergies/${allergyId}/sensitivity`, req.body);
      setOpen(false);
      onChanged();
    } catch (e) {
      setError(t(e instanceof ApiError && e.status === 403 ? "notAuthorRecord" : "saveFailed"));
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      {current.length > 0 && <span data-testid="allergy-sensitivity-chip"><StatusPill tone="warn" icon="lock" label={t("chip", { labels: current.map((c) => t(`category.${c}`)).join(", ") })} /></span>}
      {canMark && (
        <button type="button" className={styles.linkBtn} data-testid="allergy-mark-sensitive"
          onClick={() => { setSelected(current); setReason(""); setError(null); setOpen(true); }}>{t("mark")}</button>
      )}
      {open && (
        <Dialog title={t("mark")} onClose={() => setOpen(false)}>
          <fieldset>
            <legend>{t("categories")}</legend>
            {SENSITIVITY_CATEGORIES.map((c) => (
              <label key={c}>
                <input type="checkbox" checked={selected.includes(c)} onChange={() => setSelected(toggleCategory(selected, c))} /> {t(`category.${c}`)}
              </label>
            ))}
          </fieldset>
          {current.length > 0 && <div className={styles.muted}>{t("unmarkHint")}</div>}
          <label htmlFor={`allergyReason-${allergyId}`}>{t("reason")}</label>
          <input id={`allergyReason-${allergyId}`} className={styles.smallInput} value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} />
          <div className={styles.muted}>{t("reasonHint")}</div>
          {error && <div className={styles.errorInline} role="alert">{error}</div>}
          <button type="button" className={styles.linkBtn} disabled={saving} onClick={() => void submit()}>{saving ? t("saving") : t("save")}</button>
        </Dialog>
      )}
    </>
  );
}
