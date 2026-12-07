"use client";

// CLN-048: the clinic's procedure catalogue (DERM-02): name, charge code, consent form match, pre-care and post-care text as the clinic
// wrote it. Adding or editing is absent without clinical:approve. Post-care text goes to the patient as a secure link after a session.
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslations } from "next-intl";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import Can from "../../components/ui/Can";
import { api, reasonText } from "../../lib/api";
import { getter, key } from "../../lib/query";
import { EMPTY_ITEM, KINDS, itemDraft, itemProblem, kindOf, type ItemDraft, type Kind, type SpecialtyProcedure } from "../../lib/procedures";
import s from "./procedures.module.css";

export const catalogueKey = (profile: string) => key("specialty-procedures", { profile });

export function useCatalogue(profile: string) {
  return useQuery({ queryKey: catalogueKey(profile), queryFn: getter<{ items: SpecialtyProcedure[] }>(`/specialty/procedures?profile=${encodeURIComponent(profile)}`), staleTime: 60_000 });
}

export default function ProcedureCatalogue({ profile, writable }: { profile: string; writable: boolean }) {
  const t = useTranslations("shell.procedures");
  const qc = useQueryClient();
  const q = useCatalogue(profile);
  const [draft, setDraft] = useState<ItemDraft | null>(null);
  const [editing, setEditing] = useState(false); // the name is the item's identity: renaming would add a second item
  const save = useMutation({
    mutationFn: (d: ItemDraft) => api.post("/specialty/procedures", { name: d.name.trim(), chargeCode: d.chargeCode.trim(), kind: d.kind, profile, preCare: d.preCare, postCare: d.postCare }),
    onSuccess: () => { setDraft(null); void qc.invalidateQueries({ queryKey: catalogueKey(profile) }); },
  });
  const problem = draft ? itemProblem(draft) : null;
  const set = (patch: Partial<ItemDraft>) => setDraft((d) => (d ? { ...d, ...patch } : d));
  const open = (d: ItemDraft, edit: boolean) => { save.reset(); setEditing(edit); setDraft(d); };

  return (
    <section aria-label={t("catalogue")} className={s.block}>
      <div className={s.row}>
        <h2 className={s.heading}>{t("catalogue")}</h2>
        {writable && <Can permission="clinical:approve"><button type="button" className={s.primary} onClick={() => open(EMPTY_ITEM, false)}>{t("addItem")}</button></Can>}
      </div>
      {q.isPending && <Skeleton rows={3} label={t("loading")} />}
      {q.isError && <ErrorState message={reasonText(q.error, t("loadFailed"))} onRetry={() => void q.refetch()} retryLabel={t("retry")} />}
      {q.data && q.data.items.length === 0 && <EmptyState icon="inbox" title={t("empty")} hint={t("emptyHint")} />}
      {q.data && q.data.items.length > 0 && (
        <ul className={s.list}>
          {q.data.items.map((p) => (
            <li key={p.id} className={s.item}>
              <div className={s.row}>
                <strong>{p.name}</strong>
                <span className={s.pill}>{t(`kind_${kindOf(p)}`)}</span>
                <span className={s.muted}>{t("chargeCode", { code: p.chargeCode })}</span>
                <span className={s.muted}>{p.consentTemplateId ? t("consentMatched") : t("consentMissing")}</span>
                {writable && <Can permission="clinical:approve"><button type="button" className={s.secondary} onClick={() => open(itemDraft(p), true)}>{t("edit")}</button></Can>}
              </div>
              {p.preCare && <p className={s.care}><span className={s.muted}>{t("preCare")}</span> {p.preCare}</p>}
              {p.postCare ? <p className={s.care}><span className={s.muted}>{t("postCare")}</span> {p.postCare}</p> : <p className={s.muted}>{t("postCareNone")}</p>}
            </li>
          ))}
        </ul>
      )}
      {draft && (
        <form className={s.form} onSubmit={(e) => { e.preventDefault(); if (!problem) save.mutate(draft); }} aria-label={t(editing ? "edit" : "addItem")}>
          <label className={s.field}>{t("name")}<input value={draft.name} readOnly={editing} maxLength={120} onChange={(e) => set({ name: e.target.value })} /></label>
          <label className={s.field}>{t("chargeCodeLabel")}<input value={draft.chargeCode} maxLength={64} onChange={(e) => set({ chargeCode: e.target.value })} /></label>
          <label className={s.field}>{t("kind")}
            <select value={draft.kind} onChange={(e) => set({ kind: e.target.value as Kind })}>{KINDS.map((k) => <option key={k} value={k}>{t(`kind_${k}`)}</option>)}</select>
          </label>
          <label className={s.field}>{t("preCare")}<textarea rows={3} maxLength={5000} value={draft.preCare} onChange={(e) => set({ preCare: e.target.value })} /></label>
          <label className={s.field}>{t("postCare")}<textarea rows={4} maxLength={5000} value={draft.postCare} onChange={(e) => set({ postCare: e.target.value })} aria-describedby="post-care-hint" /></label>
          <p id="post-care-hint" className={s.muted}>{t("postCareHint")}</p>
          {(problem || save.isError) && <p className={s.error} role="alert">{problem ? t(problem) : reasonText(save.error, t("saveFailed"))}</p>}
          <div className={s.row}>
            <button type="submit" className={s.primary} disabled={save.isPending || problem !== null}>{save.isPending ? t("saving") : t("save")}</button>
            <button type="button" className={s.secondary} onClick={() => setDraft(null)}>{t("cancel")}</button>
          </div>
        </form>
      )}
    </section>
  );
}
