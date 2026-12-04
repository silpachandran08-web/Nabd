"use client";

// CLN-017: tasks the doctor handed to nursing that a nurse declined, with the reason (GET /v1/nursing/tasks?view=created&status=declined).
// Absent without nursing:view or clinical:view; a failed read says so instead of showing an empty list.
import { useCallback, useEffect, useState } from "react";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api } from "../../lib/api";
import { can } from "../../lib/permissions";
import styles from "./myDay.module.css";

type Declined = { id: string; title: string; patientName: string; declineReason: string | null };

export default function NurseTaskDeclines() {
  const allowed = can("nursing:view") || can("clinical:view");
  const [items, setItems] = useState<Declined[] | null>(null);
  const [failed, setFailed] = useState(false);
  const load = useCallback(async () => {
    try {
      setItems((await api.get<{ items: Declined[] }>("/nursing/tasks?view=created&status=declined")).items);
      setFailed(false);
    } catch {
      setFailed(true);
    }
  }, []);
  useEffect(() => {
    if (!allowed) return;
    const first = setTimeout(() => void load(), 0);
    const t = setInterval(() => void load(), 30_000);
    return () => { clearTimeout(first); clearInterval(t); };
  }, [allowed, load]);
  if (!allowed) return null;
  return (
    <section className={styles.card} aria-label="Declined nursing tasks">
      <h2 className={styles.cardTitle}>Declined nursing tasks {items && items.length > 0 && <span className={styles.count}>{items.length}</span>}</h2>
      {failed && !items ? <ErrorState message="Couldn't load the declined tasks." onRetry={() => void load()} />
        : items === null ? <Skeleton rows={2} label="Loading declined tasks" />
        : items.length === 0 ? <EmptyState icon="check" title="No declined tasks." />
        : (
          <ul className={styles.list}>
            {items.map((t) => (
              <li key={t.id} className={styles.drow}>
                <span className={styles.qmain}><span className={styles.qname}>{t.title} · {t.patientName}</span><span className={styles.hint}>{t.declineReason}</span></span>
              </li>
            ))}
          </ul>
        )}
    </section>
  );
}
