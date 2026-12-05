"use client";

import styles from "./nursing.module.css";
import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { key, prefix } from "../../lib/query";
import StatusPill from "../ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api } from "../../lib/api";
import { can } from "../../lib/permissions";
import { getStaffId } from "../../lib/session";
import { detailOf } from "./model";
import { taskActions, taskLook, type NursingTask, type NursingTaskList } from "./tasksModel";

const REFRESH_MS = 15_000;

// CLN-017: the nurse's tasks, above the orders. view=role lists tasks for my role (a charge nurse also sees every escalated one); view=mine the ones
// handed to me or taken by me. Acknowledge, complete and decline are the server's compare-and-set moves; a lost race shows the server's reason.
export default function NursingTasksPanel() {
  const mayEdit = can("nursing:edit");
  const [actionError, setActionError] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [form, setForm] = useState<{ id: string; kind: "complete" | "decline"; text: string } | null>(null);
  const me = getStaffId();

  const qc = useQueryClient();
  const q = useQuery({
    queryKey: key("nursing", { list: "tasks" }),
    refetchInterval: REFRESH_MS,
    queryFn: async ({ signal }) => {
      const [role, mine] = await Promise.all([api.get<NursingTaskList>("/nursing/tasks?view=role", { signal }), api.get<NursingTaskList>("/nursing/tasks?view=mine", { signal })]);
      const seen = new Map<string, NursingTask>();
      [...role.items, ...mine.items].forEach((t) => seen.set(t.id, t));
      return [...seen.values()].sort((a, b) => a.dueAt.localeCompare(b.dueAt));
    },
  });
  const items = q.data ?? null;
  const error = q.error ? detailOf(q.error, "Couldn't load the tasks.") : null;
  const load = () => qc.invalidateQueries({ queryKey: prefix("nursing") });

  async function act(id: string, action: "acknowledge" | "complete" | "decline", body: Record<string, string> = {}) {
    setBusy(id);
    setActionError(null);
    try {
      await api.post(`/nursing/tasks/${id}/${action}`, body);
      setForm(null);
    } catch (e) {
      setActionError(detailOf(e, "Couldn't update the task."));
    } finally {
      setBusy(null);
      void load();
    }
  }

  return (
    <section className={styles.card} aria-label="Tasks from doctors">
      <h2 className={styles.sectionTitle}>Tasks {items && items.length > 0 && <span className={styles.pillCount}>{items.length}</span>}</h2>
      {actionError && <div className={styles.banner} role="alert">{actionError}</div>}
      {items === null && !error && <Skeleton rows={2} label="Loading tasks" />}
      {items === null && error && <ErrorState message={error} onRetry={() => void load()} />}
      {items && error && <div className={styles.banner} role="alert">{error} Showing the last loaded tasks. <button type="button" className={styles.smallBtn} onClick={() => void load()}>Retry</button></div>}
      {items && items.length === 0 && <EmptyState icon="check" title="No open tasks" hint="Tasks a doctor hands to nursing appear here." />}
      {items && items.length > 0 && (
        <ul className={styles.taskList}>
          {items.map((t) => {
            const look = taskLook(t);
            const a = taskActions(t, me, mayEdit);
            return (
              <li key={t.id} className={look.tone === "danger" ? styles.taskRowRed : styles.taskRow}>
                <div className={styles.taskMain}>
                  <strong>{t.title}</strong> <span>{t.patientName}</span>
                  <span> · due {new Date(t.dueAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}</span>
                  {t.details && <div>{t.details}</div>}
                </div>
                <StatusPill tone={look.tone} label={look.label} />
                {(a.acknowledge || a.complete || a.decline) && (
                  <div className={styles.headerActions}>
                    {a.acknowledge && <button type="button" className={styles.actionBtn} disabled={busy === t.id} onClick={() => void act(t.id, "acknowledge")}>I&apos;ve got it</button>}
                    {a.complete && <button type="button" className={styles.actionBtn} onClick={() => setForm({ id: t.id, kind: "complete", text: "" })}>Complete</button>}
                    {a.decline && <button type="button" className={styles.smallBtn} onClick={() => setForm({ id: t.id, kind: "decline", text: "" })}>Decline</button>}
                  </div>
                )}
                {form?.id === t.id && (
                  <form className={styles.taskForm} onSubmit={(e) => { e.preventDefault(); void act(t.id, form.kind, form.kind === "complete" ? { note: form.text } : { reason: form.text }); }}>
                    <label>{form.kind === "complete" ? "Note (optional)" : "Reason"}
                      <input className={styles.input} maxLength={form.kind === "complete" ? 1000 : 500} value={form.text} required={form.kind === "decline"} onChange={(e) => setForm({ ...form, text: e.target.value })} />
                    </label>
                    <button type="submit" className={styles.actionBtn} disabled={busy === t.id}>{form.kind === "complete" ? "Save" : "Decline task"}</button>
                    <button type="button" className={styles.smallBtn} onClick={() => setForm(null)}>Cancel</button>
                  </form>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}
