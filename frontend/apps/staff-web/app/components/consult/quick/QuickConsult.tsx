"use client";

// CLN-045 / GP-01: the quick-consult layout of an open visit: reason and nurse vitals (read-only), complaint chips that write to
// Subjective, diagnosis favourites, the same prescription card (favourite sets, repeat-last, every allergy check and the sign
// dialog are the full consult's, unchanged), follow-up chips, and Done in the action bar. It owns no clinical state: the note, the
// diagnosis rows and the prescription are the ones the full editor uses, so "Full note" shows exactly the same data.
import { useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { can } from "../../../lib/permissions";
import { getter, key } from "../../../lib/query";
import { Skeleton } from "../../ui/StateViews";
import type { CloseIssue } from "../closeout/closeLogic";
import type { ClinicalContext } from "../clinical";
import DiagnosisCombobox, { type DiagnosisVisit } from "../diagnosis/DiagnosisCombobox";
import { useNoteFieldLabels } from "../noteLabels";
import { sortTemplates, type NoteTemplate } from "../noteTemplates";
import type { Row } from "../shared";
import type { NoteDraft } from "../visit/types";
import VitalsCard from "../VitalsCard";
import { hasPhrase, phraseChips, togglePhrase } from "./quickModel";
import styles from "../consult.module.css";
import p from "../consultParts.module.css";

type Props = {
  entry: Row; ctx: ClinicalContext; onRetryCtx: () => void;
  note: NoteDraft; disabled: boolean; onChange: (field: keyof NoteDraft, value: string) => void;
  visit: DiagnosisVisit; blockers: CloseIssue[]; onFull: () => void;
  /** The prescription card and the follow-up panel, each already inside its own error boundary. */
  rx: ReactNode; followUp: ReactNode;
};

export default function QuickConsult({ entry, ctx, onRetryCtx, note, disabled, onChange, visit, blockers, onFull, rx, followUp }: Props) {
  const t = useTranslations("consult.quickConsult");
  const g = useTranslations("glossary");
  const L = useNoteFieldLabels();
  const mayWrite = can("clinical:edit") && !disabled;
  const q = useQuery({ queryKey: key("note-templates"), queryFn: getter<NoteTemplate[]>("/clinical/note-templates"), staleTime: 60_000, enabled: can("clinical:edit") });

  const chips = q.data ? phraseChips(sortTemplates(q.data)) : [];

  return (
    <>
      <div className={p.row}>
        <h2 className={p.cardTitle} data-testid="quick-consult-title">{t("title")}</h2>
        <button type="button" className={`${p.btn} ${p.chipTouch}`} onClick={onFull} data-testid="quick-full-note">{t("fullNote")}</button>
      </div>

      <section className={p.card} aria-label={g("soap.presentingComplaint")}>
        <h3 className={p.cardTitle}>{g("soap.presentingComplaint")}</h3>
        {entry.presentingComplaint?.trim() ? <p className={p.complaint}>{entry.presentingComplaint}</p> : <p className={p.muted}>{t("noReason")}</p>}
      </section>

      <VitalsCard vitals={ctx.vitals} onRetry={onRetryCtx} />

      <section className={p.card} aria-label={t("complaints")}>
        <h3 className={p.cardTitle}>{t("complaints")}</h3>
        {mayWrite && q.isPending && <Skeleton rows={1} label={t("loadingChips")} />}
        {mayWrite && q.isError && (
          <div className={`${p.notice} ${p.noticeWarn}`} role="alert">
            <span>{t("chipsFailed")}{" "}<button type="button" className={p.linkBtn} onClick={() => void q.refetch()}>{t("retry")}</button></span>
          </div>
        )}
        {mayWrite && q.isSuccess && chips.length === 0 && <p className={p.muted}>{t("noChips")}</p>}
        {mayWrite && chips.length > 0 && (
          <div className={p.row} role="group" aria-label={t("complaints")} data-testid="quick-complaint-chips">
            {chips.map((c) => {
              const on = hasPhrase(note.subjective, c.text);
              return (
                <button key={c.id} type="button" aria-pressed={on} className={`${p.chip} ${p.chipTouch} ${on ? p.chipOn : ""}`}
                  onClick={() => onChange("subjective", togglePhrase(note.subjective, c.text))}>{c.label}</button>
              );
            })}
          </div>
        )}
        <div className={styles.noteField}>
          <label className={styles.noteLabel} htmlFor="subjective">{L.subjective}</label>
          <textarea id="subjective" className={styles.textarea} value={note.subjective} disabled={disabled} onChange={(e) => onChange("subjective", e.target.value)} />
        </div>
      </section>

      <section className={p.card} aria-label={g("diagnosis.label")}>
        <h3 className={p.cardTitle}>{g("diagnosis.label")}</h3>
        <DiagnosisCombobox key={visit.entryId} visit={visit} value={note.diagnosis} disabled={disabled} inputClassName={styles.input} favouriteChips onChange={(v) => onChange("diagnosis", v)} />
      </section>

      {rx}
      {followUp}

      {blockers.length > 0 && (
        <p className={`${p.notice} ${p.noticeWarn}`} role="status" data-testid="quick-done-blockers">
          {t("doneNeeds", { items: blockers.map((b) => t(`blocker.${b}`)).join("; ") })}
        </p>
      )}
    </>
  );
}
