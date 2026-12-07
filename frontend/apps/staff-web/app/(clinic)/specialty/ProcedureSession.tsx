"use client";

// CLN-048: record a peel or laser session for the open visit (DERM-03): the item's own settings fields, reaction grade, next due.
// Absent without specialty_derm:edit. A fluence above the clinic's ceiling for the patient's Fitzpatrick type asks for a reason;
// a session without signed consent is refused by the server (CLN-014) and its message is shown.
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import { ApiError, api, reasonText } from "../../lib/api";
import { prefix } from "../../lib/query";
import { EMPTY_SESSION, REACTION_GRADES, asksForReason, sessionBody, sessionProblem, type SessionDraft, type SpecialtyProcedure } from "../../lib/procedures";
import s from "./procedures.module.css";

export default function ProcedureSession({ items, visitId }: { items: SpecialtyProcedure[]; visitId: string | null }) {
  const t = useTranslations("shell.procedures");
  const qc = useQueryClient();
  const [draft, setDraft] = useState<SessionDraft>(EMPTY_SESSION);
  const [needReason, setNeedReason] = useState(false);
  const item = items.find((p) => p.id === draft.procedureId);
  const fields = item?.sessionFields ?? [];
  const send = useMutation({
    mutationFn: () => api.post("/specialty/sessions", sessionBody(draft, fields, visitId ?? "", needReason)),
    onSuccess: () => { setDraft(EMPTY_SESSION); setNeedReason(false); void qc.invalidateQueries({ queryKey: prefix("specialty-sessions") }); },
    onError: (e) => { if (e instanceof ApiError && asksForReason(e.problem)) setNeedReason(true); },
  });
  const problem = sessionProblem(draft, fields, visitId) ?? (needReason && draft.reason.trim() === "" ? "reasonRequired" : null);
  const set = (patch: Partial<SessionDraft>) => setDraft((d) => ({ ...d, ...patch }));

  return (
    <section aria-label={t("session")} className={s.block}>
      <h2 className={s.heading}>{t("session")}</h2>
      {!visitId && <p className={s.muted}>{t("needVisit")}</p>}
      {send.isSuccess && <p className={s.ok} role="status">{t("recorded")}</p>}
      <form className={s.form} onSubmit={(e) => { e.preventDefault(); if (!problem) send.mutate(); }}>
        <label className={s.field}>{t("procedure")}
          <select value={draft.procedureId} onChange={(e) => { send.reset(); setNeedReason(false); setDraft({ ...EMPTY_SESSION, procedureId: e.target.value }); }}>
            <option value="">{t("pickProcedure")}</option>
            {items.map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
          </select>
        </label>
        {fields.map((f) => (
          <label key={f.key} className={s.field}>{f.label}{f.unit ? ` (${f.unit})` : ""}{f.required ? " *" : ""}
            <input value={draft.values[f.key] ?? ""} inputMode={f.type === "string" ? "text" : "decimal"} onChange={(e) => set({ values: { ...draft.values, [f.key]: e.target.value } })} />
          </label>
        ))}
        <label className={s.field}>{t("grade")}
          <select value={draft.grade} onChange={(e) => set({ grade: e.target.value })}>
            <option value="">{t("pickGrade")}</option>
            {REACTION_GRADES.map((g) => <option key={g} value={g}>{g}</option>)}
          </select>
        </label>
        <label className={s.field}>{t("nextDue")}<input type="number" min={1} max={730} value={draft.nextDue} onChange={(e) => set({ nextDue: e.target.value })} /></label>
        {needReason && (
          <label className={s.field}>{t("reason")}
            <textarea rows={2} maxLength={500} value={draft.reason} onChange={(e) => set({ reason: e.target.value })} />
          </label>
        )}
        {needReason && send.error instanceof ApiError && <p className={s.warn} role="alert">{reasonText(send.error, t("saveFailed"))}</p>}
        {send.isError && !needReason && <p className={s.error} role="alert">{reasonText(send.error, t("saveFailed"))}</p>}
        {problem && visitId && draft.procedureId && <p className={s.muted}>{t(problem)}</p>}
        <button type="submit" className={s.primary} disabled={send.isPending || problem !== null}>{send.isPending ? t("saving") : t("record")}</button>
      </form>
    </section>
  );
}
