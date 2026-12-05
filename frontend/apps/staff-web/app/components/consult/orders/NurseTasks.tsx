"use client";

// CLN-017: the doctor's 'Task for nurse' quick action (templates dressing, injection, call back, ECG) and this visit's tasks with the nurse's answer.
// Create = nursing:create or clinical:edit; reading = nursing:view or clinical:view. No permission, no control.
import { useTranslations } from "next-intl";
import { useCallback, useEffect, useState } from "react";
import { can } from "../../../lib/permissions";
import { api, ApiError } from "../../../lib/api";
import Icon from "../../ui/Icon";
import StatusPill from "../../ui/StatusPill";
import { Skeleton } from "../../ui/StateViews";
import { DUE_CHOICES, NURSE_ROLE, TASK_TEMPLATES, dueAtIso, sortVisitTasks, type TaskTemplate, type VisitTask } from "../nurseTasks";
import s from "../consultParts.module.css";

export default function NurseTasks({ queueEntryId, patientId }: { queueEntryId: string; patientId: string }) {
  const tx = useTranslations("consult.nurseTasks");
  const mayCreate = can("nursing:create") || can("clinical:edit");
  const mayList = can("nursing:view") || can("clinical:view");
  const [tasks, setTasks] = useState<VisitTask[] | null>(null);
  const [loadError, setLoadError] = useState(false);
  const [template, setTemplate] = useState<TaskTemplate>("dressing");
  const [minutes, setMinutes] = useState<number>(DUE_CHOICES[0]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    setLoadError(false);
    try {
      setTasks((await api.get<{ items: VisitTask[] }>(`/nursing/tasks?view=created&status=all&queueEntryId=${queueEntryId}`)).items);
    } catch {
      setLoadError(true);
    }
  }, [queueEntryId]);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setTasks(mayList ? null : []);
    if (mayList) void load();
  }, [load, mayList]);

  if (!mayCreate && !mayList) return null;

  async function create() {
    setBusy(true);
    setError(null);
    try {
      const body = { patientId, queueEntryId, assignee: { role: NURSE_ROLE }, title: tx(`template.${template}`), dueAt: dueAtIso(Date.now(), minutes) };
      await api.post("/nursing/tasks", body);
      if (mayList) void load();
    } catch (e) {
      setError(e instanceof ApiError && e.detail ? e.detail : tx("notCreated"));
    } finally {
      setBusy(false);
    }
  }

  const sorted = sortVisitTasks(tasks ?? []);
  return (
    <section className={s.card} aria-label={tx("title")}>
      <h3 className={s.cardTitle}>{tx("title")}</h3>
      {mayCreate && (
        <div className={`${s.row} ${s.myM}`}>
          <select className={s.btn} aria-label={tx("templateLabel")} value={template} onChange={(e) => setTemplate(e.target.value as TaskTemplate)}>
            {TASK_TEMPLATES.map((k) => <option key={k} value={k}>{tx(`template.${k}`)}</option>)}
          </select>
          <select className={s.btn} aria-label={tx("dueLabel")} value={minutes} onChange={(e) => setMinutes(Number(e.target.value))}>
            {DUE_CHOICES.map((m) => <option key={m} value={m}>{tx("dueIn", { minutes: m })}</option>)}
          </select>
          <button type="button" className={s.btn} disabled={busy} onClick={() => void create()}><Icon name="plus" size={14} /> {busy ? tx("saving") : tx("send")}</button>
        </div>
      )}
      {error && <div className={`${s.notice} ${s.noticeDanger}`} role="alert"><Icon name="alert" size={16} /><span>{error}</span></div>}
      {mayList && tasks === null && !loadError && <Skeleton rows={2} label={tx("loading")} />}
      {loadError && (
        <div className={`${s.notice} ${s.noticeDanger}`} role="alert">
          <Icon name="alert" size={16} /><span>{tx("loadFailed")} <button type="button" className={s.linkBtn} onClick={() => void load()}>{tx("retry")}</button></span>
        </div>
      )}
      {mayList && tasks !== null && sorted.length === 0 && <p className={s.muted}>{tx("none")}</p>}
      {sorted.length > 0 && (
        <ul className={s.list} aria-label={tx("title")}>
          {sorted.map((t) => (
            <li key={t.id} className={s.orderRow}>
              <div className={s.listRow}>
                <strong>{t.title}</strong>
                <StatusPill tone={t.status === "declined" ? "danger" : t.status === "done" ? "ok" : t.status === "acknowledged" ? "info" : "warn"}
                  label={t.status === "acknowledged" ? tx("hasIt", { name: t.acknowledgedByName ?? "" }) : tx(`status.${t.status}`)} />
              </div>
              {t.status === "declined" && t.declineReason && <span className={s.muted}>{tx("declinedBecause", { reason: t.declineReason })}</span>}
              {t.status === "done" && t.completionNote && <span className={s.muted}>{t.completionNote}</span>}
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
