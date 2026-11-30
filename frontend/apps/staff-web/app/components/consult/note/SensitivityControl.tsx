"use client";

// IDC-028: the visit note's sensitivity labels. A lock chip shows the labels the server applied (department specialty,
// ICD codes, the author's mark); "Mark sensitive" in the note's menu adds categories with a reason. The menu item is
// absent without clinical:edit. Reloads after each autosave, since the server labels on write.
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import Dialog from "../../ui/Dialog";
import Icon from "../../ui/Icon";
import { ErrorState, Skeleton } from "../../ui/StateViews";
import StatusPill from "../../ui/StatusPill";
import { knownLabels, markRequest, SENSITIVITY_CATEGORIES, toggleCategory, type SensitivityCategory } from "../../../lib/sensitivity";
import type { AuthedFetch } from "../shared";
import styles from "../consult.module.css";

type Load = { state: "loading" } | { state: "error" } | { state: "none" } | { state: "ok"; noteId: string; labels: SensitivityCategory[] };

export default function SensitivityControl({ authedFetch, entryId, canMark, refreshKey }: {
  authedFetch: AuthedFetch; entryId: string; canMark: boolean; refreshKey: unknown;
}) {
  const t = useTranslations("consult.sensitivity");
  const [load, setLoad] = useState<Load>({ state: "loading" });
  const [menuOpen, setMenuOpen] = useState(false);
  const [dialogOpen, setDialogOpen] = useState(false);
  const [selected, setSelected] = useState<SensitivityCategory[]>([]);
  const [reason, setReason] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const reload = useCallback(async () => {
    const res = await authedFetch(`/clinical/notes/${entryId}`).catch(() => null);
    if (res?.status === 404) return setLoad({ state: "none" });
    if (!res?.ok) return setLoad({ state: "error" });
    const note = await res.json();
    setLoad({ state: "ok", noteId: note.id, labels: knownLabels(note.sensitivity) });
  }, [authedFetch, entryId]);

  useEffect(() => { void reload(); }, [reload, refreshKey]);

  if (load.state === "loading") return <Skeleton rows={1} label={t("loading")} />;
  if (load.state === "error") return <ErrorState message={t("loadFailed")} onRetry={() => { setLoad({ state: "loading" }); void reload(); }} />;
  if (load.state === "none") return null; // nothing written yet: nothing to label

  const noteId = load.noteId;
  async function submit() {
    const req = markRequest(selected, reason);
    if (!req.ok) return setError(t(req.error));
    setSaving(true);
    setError(null);
    try {
      const res = await authedFetch(`/clinical/notes/${noteId}/sensitivity`, { method: "POST", body: JSON.stringify(req.body) });
      if (res?.ok) {
        const body = await res.json();
        setLoad({ state: "ok", noteId, labels: knownLabels(body.sensitivity) });
        setDialogOpen(false);
      } else {
        setError(t(res?.status === 403 ? "notAuthor" : "saveFailed"));
      }
    } catch {
      setError(t("saveFailed"));
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className={styles.followUpControls} data-testid="sensitivity-control">
      {load.labels.length > 0
        ? <span data-testid="sensitivity-chip"><StatusPill tone="warn" icon="lock" label={t("chip", { labels: load.labels.map((c) => t(`category.${c}`)).join(", ") })} /></span>
        : <span className={styles.saveStatus}>{t("none")}</span>}
      {canMark && (
        <span>
          <button type="button" className={styles.backBtn} aria-haspopup="menu" aria-expanded={menuOpen} aria-label={t("menu")} onClick={() => setMenuOpen(!menuOpen)}><Icon name="more" size={16} /></button>
          {menuOpen && (
            <span role="menu">
              <button type="button" role="menuitem" className={styles.backBtn} data-testid="mark-sensitive"
                onClick={() => { setMenuOpen(false); setSelected(load.labels); setReason(""); setError(null); setDialogOpen(true); }}>{t("mark")}</button>
            </span>
          )}
        </span>
      )}
      {dialogOpen && (
        <Dialog title={t("mark")} onClose={() => setDialogOpen(false)}>
          <fieldset className={styles.noteField}>
            <legend className={styles.noteLabel}>{t("categories")}</legend>
            {SENSITIVITY_CATEGORIES.map((c) => (
              <label key={c}>
                <input type="checkbox" checked={selected.includes(c)} onChange={() => setSelected(toggleCategory(selected, c))} /> {t(`category.${c}`)}
              </label>
            ))}
          </fieldset>
          <div className={`${styles.noteField} ${styles.mtS}`}>
            <label className={styles.noteLabel} htmlFor="sensitivityReason">{t("reason")}</label>
            <input id="sensitivityReason" className={styles.input} value={reason} maxLength={500} aria-describedby="sensitivityReasonHint" onChange={(e) => setReason(e.target.value)} />
            <span id="sensitivityReasonHint" className={styles.saveStatus}>{t("reasonHint")}</span>
          </div>
          {error && <div className={styles.errorState} role="alert">{error}</div>}
          <button type="button" className={`${styles.completeBtn} ${styles.mtS}`} disabled={saving} onClick={() => void submit()}>
            {saving ? t("saving") : t("save")}
          </button>
        </Dialog>
      )}
    </div>
  );
}
