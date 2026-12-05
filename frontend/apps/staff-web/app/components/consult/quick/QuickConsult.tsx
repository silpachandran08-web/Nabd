"use client";

// CLN-045 / GP-01: the quick-consult layout of an open visit: reason and nurse vitals (read-only), complaint chips that write to
// Subjective, diagnosis favourites, the same prescription card (favourite sets, repeat-last, every allergy check and the sign
// dialog are the full consult's, unchanged), follow-up chips, and Done in the action bar. It owns no clinical state: the note, the
// diagnosis rows and the prescription are the ones the full editor uses, so "Full note" shows exactly the same data.
import { useTranslations } from "next-intl";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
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
import { PHONE_TABS, type PhoneTab } from "./phoneModel";
import { usePhone } from "./usePhone";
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

  // CLN-009: on a phone the three jobs sit on three tabs (everything stays mounted, so nothing is lost on a switch); wider screens show all.
  const phone = usePhone();
  const [tab, setTab] = useState<PhoneTab>("note");
  const show = (w: PhoneTab) => !phone || tab === w;

  const chips = q.data ? phraseChips(sortTemplates(q.data)) : [];

  return (
    <>
      <div className={p.row}>
        <h2 className={p.cardTitle} data-testid="quick-consult-title">{t("title")}</h2>
        <button type="button" className={`${p.btn} ${p.chipTouch}`} onClick={onFull} data-testid="quick-full-note">{t("fullNote")}</button>
      </div>

      {phone && (
        <div className={styles.phoneTabs} role="tablist" aria-label={t("title")} data-testid="quick-phone-tabs">
          {PHONE_TABS.map((w) => (
            <button key={w} type="button" role="tab" id={`quick-tab-${w}`} aria-selected={tab === w} aria-controls={`quick-panel-${w}`} className={styles.phoneTab}
              onClick={() => setTab(w)} data-testid={`quick-tab-${w}`}>{t(`tab.${w}`)}</button>
          ))}
        </div>
      )}

      <div id="quick-panel-note" role={phone ? "tabpanel" : undefined} aria-labelledby={phone ? "quick-tab-note" : undefined} hidden={!show("note")}>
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

      </div>

      <div id="quick-panel-rx" role={phone ? "tabpanel" : undefined} aria-labelledby={phone ? "quick-tab-rx" : undefined} hidden={!show("rx")}>{rx}</div>
      <div id="quick-panel-done" role={phone ? "tabpanel" : undefined} aria-labelledby={phone ? "quick-tab-done" : undefined} hidden={!show("done")}>
      {followUp}

      {blockers.length > 0 && (
        <p className={`${p.notice} ${p.noticeWarn}`} role="status" data-testid="quick-done-blockers">
          {t("doneNeeds", { items: blockers.map((b) => t(`blocker.${b}`)).join("; ") })}
        </p>
      )}
      </div>
    </>
  );
}
