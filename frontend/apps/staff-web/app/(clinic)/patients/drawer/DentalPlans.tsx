"use client";

import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import styles from "../patients.module.css";
import { api } from "../../../lib/api";
import { getter, key } from "../../../lib/query";
import { ErrorSummary, failText, useFormErrors } from "../../../lib/formErrors";
import { nextStage, progress, type DentalPlan } from "../../../lib/dentalPlans";
import { clinicToday } from "../../../lib/clinicTime";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";

const KINDS = ["implant", "crown", "ortho", "general"] as const;
const LAB = ["", "sent", "due_back", "received"] as const;
type Draft = { name: string; teeth: string; plannedOn: string; labPartner: string };
const blank = (): Draft => ({ name: "", teeth: "", plannedOn: "", labPartner: "" });

export const plansKey = (patientId: string) => key("dental-plans", { patientId });

// CLN-051: staged plans for one patient. Edit controls are absent (not disabled) without specialty_dental:edit.
export default function DentalPlans({ patientId, dentalEdit }: { patientId: string; dentalEdit: boolean }) {
  const qc = useQueryClient();
  const fe = useFormErrors("dp");
  const q = useQuery({ queryKey: plansKey(patientId), queryFn: getter<{ items: DentalPlan[] }>(`/specialty/dental/plans?patientId=${patientId}`) });
  const [kind, setKind] = useState<(typeof KINDS)[number]>("implant");
  const [drafts, setDrafts] = useState<Draft[]>([blank()]);
  const [adjustments, setAdjustments] = useState(18);
  const [startOn, setStartOn] = useState(clinicToday());
  const [busy, setBusy] = useState<string | null>(null);
  const refresh = () => qc.invalidateQueries({ queryKey: plansKey(patientId) });

  async function create() {
    setBusy("new"); fe.clear();
    try {
      const body = kind === "ortho"
        ? { patientId, kind, adjustments, startOn }
        : { patientId, kind, stages: drafts.filter((d) => d.name.trim()).map((d) => ({
            name: d.name.trim(), teeth: d.teeth.split(/[ ,]+/).filter(Boolean).map(Number), plannedOn: d.plannedOn || null, labPartner: d.labPartner.trim() || null })) };
      await api.post("/specialty/dental/plans", body);
      setDrafts([blank()]);
      await refresh();
    } catch (e) { fe.set(failText(e, "Couldn't create the plan. It has NOT been saved.")); } finally { setBusy(null); }
  }

  async function patchStage(plan: DentalPlan, stageId: string, body: Record<string, unknown>) {
    setBusy(stageId); fe.clear();
    try { await api.patch(`/specialty/dental/plans/${plan.id}/stages/${stageId}`, body); await refresh(); }
    catch (e) { fe.set(failText(e, "Couldn't update the stage. It is unchanged.")); } finally { setBusy(null); }
  }

  const setDraft = (i: number, p: Partial<Draft>) => setDrafts((d) => d.map((x, j) => (j === i ? { ...x, ...p } : x)));

  return (
    <div className={styles.section}>
      <div className={styles.sectionLabel}>Treatment plans</div>
      <ErrorSummary fe={fe} className={styles.errorInline} />
      {q.isPending ? <Skeleton rows={2} label="Loading plans" /> : q.isError ? <ErrorState message="Couldn't load the treatment plans." onRetry={() => void q.refetch()} /> :
        q.data.items.length === 0 ? <EmptyState icon="calendar" title="No treatment plans yet" /> :
        q.data.items.map((plan) => {
          const pr = progress(plan); const next = nextStage(plan);
          return (
            <div key={plan.id} className={styles.section}>
              <div className={styles.sectionLabel}>{plan.kind} · {plan.status} · {pr.done}/{pr.total}</div>
              {plan.stages.map((s) => (
                <div key={s.id} className={styles.timelineRow}>
                  <span>{s.seq}. {s.name}{s.teeth.length > 0 ? ` · ${s.teeth.join(", ")}` : ""} — {s.status}{s.plannedOn ? ` · planned ${s.plannedOn}` : ""}</span>
                  {s.labPartner && <span className={styles.muted}>Lab: {s.labPartner} · {s.labStatus ?? "not sent"}{s.dueBackOn ? ` · due back ${s.dueBackOn}` : ""}{s.overdue ? " · OVERDUE" : ""}</span>}
                  {s.missedAdjustment && <span className={styles.muted}>Missed adjustment</span>}
                  {dentalEdit && s.status === "planned" && (
                    <div className={styles.allergyForm}>
                      {s.labPartner && (
                        <select className={styles.smallInput} aria-label={`Lab status for stage ${s.seq}`} value={s.labStatus ?? ""} disabled={busy === s.id}
                          onChange={(e) => e.target.value && patchStage(plan, s.id, { labStatus: e.target.value, dueBackOn: s.dueBackOn })}>
                          {LAB.map((l) => <option key={l} value={l}>{l ? l.replace("_", " ") : "lab status"}</option>)}
                        </select>
                      )}
                      {s.labPartner && (
                        <input type="date" className={styles.smallInput} aria-label={`Lab due back for stage ${s.seq}`} defaultValue={s.dueBackOn ?? ""} disabled={busy === s.id}
                          onBlur={(e) => e.target.value && e.target.value !== s.dueBackOn && patchStage(plan, s.id, { labStatus: s.labStatus ?? "sent", dueBackOn: e.target.value })} />
                      )}
                      {next?.id === s.id && <button className={styles.linkBtn} disabled={busy === s.id} onClick={() => patchStage(plan, s.id, { status: "done" })}>Mark done</button>}
                      {next?.id === s.id && <button className={styles.linkBtn} disabled={busy === s.id} onClick={() => patchStage(plan, s.id, { status: "skipped" })}>Skip</button>}
                    </div>
                  )}
                </div>
              ))}
            </div>
          );
        })}
      {dentalEdit && (
        <div className={styles.allergyForm}>
          <select className={styles.smallInput} aria-label="Plan kind" value={kind} onChange={(e) => setKind(e.target.value as typeof kind)}>
            {KINDS.map((k) => <option key={k} value={k}>{k}</option>)}
          </select>
          {kind === "ortho" ? (
            <>
              <input type="number" min={1} max={36} className={styles.smallInput} aria-label="Adjustments" value={adjustments} onChange={(e) => setAdjustments(Number(e.target.value))} />
              <input type="date" className={styles.smallInput} aria-label="First adjustment" value={startOn} onChange={(e) => setStartOn(e.target.value)} />
            </>
          ) : drafts.map((d, i) => (
            <div key={i} style={{ gridColumn: "1 / -1", display: "grid", gridTemplateColumns: "1fr 1fr", gap: 6 }}>
              <input className={styles.smallInput} aria-label={`Stage ${i + 1} name`} placeholder="Stage name" value={d.name} onChange={(e) => setDraft(i, { name: e.target.value })} />
              <input className={styles.smallInput} aria-label={`Stage ${i + 1} teeth (FDI)`} placeholder="Teeth, e.g. 36, 37" value={d.teeth} onChange={(e) => setDraft(i, { teeth: e.target.value })} />
              <input type="date" className={styles.smallInput} aria-label={`Stage ${i + 1} planned date`} value={d.plannedOn} onChange={(e) => setDraft(i, { plannedOn: e.target.value })} />
              <input className={styles.smallInput} aria-label={`Stage ${i + 1} lab`} placeholder="Lab (optional)" value={d.labPartner} onChange={(e) => setDraft(i, { labPartner: e.target.value })} />
            </div>
          ))}
          {kind !== "ortho" && <button className={styles.linkBtn} onClick={() => setDrafts((d) => [...d, blank()])}>Add stage</button>}
          <button className={styles.linkBtn} disabled={busy === "new"} onClick={create}>Create plan</button>
        </div>
      )}
    </div>
  );
}
