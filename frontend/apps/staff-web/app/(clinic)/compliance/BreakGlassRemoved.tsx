"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./compliance.module.css";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import { can } from "../../lib/permissions";
import { api, ApiError } from "../../lib/api";

// PLT-012: staff whose emergency access (clinical:breakGlass) an owner removed after a 'not justified' review, with a way back.
// GET /v1/break-glass/removed and POST /v1/break-glass/removed/{staffId}/restore, both staff:edit (absent without it).
type Removed = { staffId: string; staffName: string; removedAt: string };

export default function BreakGlassRemoved() {
  const t = useTranslations("common.breakGlassRemoved");
  const [items, setItems] = useState<Removed[] | null>(null);
  const [error, setError] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const keys = useRef(new Map<string, string>()); // one Idempotency-Key per attempt, reused on a retry of the same click

  const load = useCallback(async () => {
    setError(false);
    try { setItems((await api.get<{ items: Removed[] }>("/break-glass/removed")).items); } catch { setError(true); }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  async function restore(id: string) {
    setBusy(id); setProblem(null); setDone(false);
    const key = keys.current.get(id) ?? crypto.randomUUID();
    keys.current.set(id, key);
    try {
      await api.post(`/break-glass/removed/${id}/restore`, undefined, { idempotencyKey: key });
      keys.current.delete(id);
      setDone(true);
    } catch (e) {
      if (e instanceof ApiError && e.status < 500) keys.current.delete(id);
      setProblem(t("restoreError"));
    } finally { setBusy(null); }
    await load();
  }

  if (!can("staff:edit")) return null;
  return (
    <section className={styles.card} aria-labelledby="bgr-h">
      <h2 id="bgr-h" className={styles.h2}>{t("title")}</h2>
      <p className={styles.muted}>{t("intro")}</p>
      {problem && <div className={styles.error} role="alert">{problem}</div>}
      {done && !problem && <div className={styles.muted} role="status">{t("restored")}</div>}
      {items === null && !error ? <Skeleton rows={2} label={t("loading")} />
        : error ? <ErrorState message={t("loadError")} onRetry={() => void load()} />
        : items!.length === 0 ? <EmptyState icon="shield" title={t("empty")} />
        : items!.map((r) => (
          <article key={r.staffId} className={styles.req} data-testid="bg-removed">
            <div><strong>{r.staffName}</strong> <span className={styles.muted}>{t("removedOn", { date: new Date(r.removedAt).toLocaleString() })}</span></div>
            <div className={styles.actions}>
              <button type="button" className={styles.primary} disabled={busy !== null} onClick={() => void restore(r.staffId)}>
                {busy === r.staffId ? t("restoring") : t("restore")}
              </button>
            </div>
          </article>
        ))}
    </section>
  );
}
