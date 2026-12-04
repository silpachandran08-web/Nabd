"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, ApiError, errorText } from "../../lib/api";
import { can } from "../../lib/permissions";
import styles from "../../(clinic)/setup/setup.module.css";
import { preview, seriesErrorKey, validPattern, type Series } from "./invoiceSeries";

// FIN-006.4: the facility's invoice / credit-note / receipt number series. The pattern is editable (setup:edit) only before a series has issued
// its first number; after that the server answers SERIES_IN_USE and the row is read-only here (no input rendered for a used series).
export default function InvoiceSeriesPanel() {
  const t = useTranslations("billing.invoiceSeries");
  const canEdit = can("setup:edit");
  const [items, setItems] = useState<Series[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try { setItems((await api.get<{ items: Series[] }>("/organization/invoice-series")).items); }
    catch (e) { setError(errorText(e, t("loadFailed"))); }
  }, [t]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function save(s: Series) {
    const v = (draft[s.id] ?? s.prefixPattern ?? "").trim();
    if (!validPattern(v)) { setMsg(t("error.pattern")); return; }
    setBusy(s.id); setMsg(null);
    try { await api.put(`/organization/invoice-series/${s.kind}`, { prefixPattern: v }); setMsg(t("saved")); await load(); }
    catch (e) { const k = e instanceof ApiError ? seriesErrorKey(e.problem) : null; setMsg(k ? t(`error.${k}`) : errorText(e, t("saveFailed"))); }
    finally { setBusy(null); }
  }

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {error ? <ErrorState message={error} onRetry={() => void load()} />
        : items === null ? <Skeleton rows={3} label={t("loading")} />
        : items.length === 0 ? <EmptyState title={t("none")} />
        : items.map((s) => {
          const used = items.some((x) => x.kind === s.kind && x.nextNumber > 1); // the server locks a kind once any number was taken
          const value = draft[s.id] ?? s.prefixPattern ?? s.prefix;
          return (
            <div key={s.id} className={styles.row}>
              <div className={styles.field}>
                <label className={styles.label} htmlFor={`ser-${s.id}`}>{t(`kind.${s.kind}`)} · {s.fiscalYear}</label>
                {canEdit && !used
                  ? <input id={`ser-${s.id}`} className={styles.input} maxLength={40} value={value} onChange={(e) => setDraft((d) => ({ ...d, [s.id]: e.target.value }))} />
                  : <span id={`ser-${s.id}`}>{s.prefix}</span>}
                <span className={styles.hint}>{t("next", { example: used || !validPattern(value) ? `${s.prefix}${String(s.nextNumber).padStart(s.pad, "0")}` : preview(value, s) })}</span>
              </div>
              {canEdit && !used && <button className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy !== null} onClick={() => void save(s)}>{t("save")}</button>}
              {used && <span className={styles.hint}>{t("locked")}</span>}
            </div>
          );
        })}
      {msg && <div role="status" className={styles.hint}>{msg}</div>}
    </div>
  );
}
