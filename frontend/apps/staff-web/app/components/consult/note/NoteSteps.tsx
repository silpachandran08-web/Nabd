"use client";

// FEF-030: the note fields of the Reason / Examine / Assess / Plan steps. Each is a small component over the note editor's state.
import { useTranslations } from "next-intl";
import { useMemo } from "react";
import { useQuery } from "@tanstack/react-query";
import { getter, key } from "../../../lib/query";
import { expandPhrase, phraseMap, visibleSections, type ClinicalSettings, type SmartPhrase } from "../../../lib/smartPhrases";
import { useNoteFieldLabels } from "../noteLabels";
import { can } from "../../../lib/permissions";
import type { AuthedFetch, PatientDetail, Row } from "../shared";
import type { ClinicalContext } from "../clinical";
import DiagnosisCombobox, { type DiagnosisVisit } from "../diagnosis/DiagnosisCombobox";
import NoteTemplates from "../NoteTemplates.tsx";
import SpecialtySlot from "../specialty/SpecialtySlot";
import VitalsCard from "../VitalsCard";
import type { NoteDraft } from "../visit/types";
import styles from "../consult.module.css";
import p from "../consultParts.module.css";

type Field = keyof NoteDraft;
export type NoteFieldProps = { note: NoteDraft; disabled: boolean; onChange: (field: Field, value: string) => void };

type SoapField = "subjective" | "objective" | "assessment" | "plan";

/** CLN-011: the doctor's smart phrases (personal over clinic) and the note sections the clinic or doctor chose. */
function useNoteAids() {
  const phrases = useQuery({ queryKey: key("smart-phrases"), queryFn: getter<{ items: SmartPhrase[] }>("/clinical/smart-phrases"), staleTime: 60_000, enabled: can("clinical:edit") });
  const settings = useQuery({ queryKey: key("clinical-settings"), queryFn: getter<ClinicalSettings>("/clinical/settings"), staleTime: 60_000, enabled: can("clinical:view") });
  const map = useMemo(() => phraseMap(phrases.data?.items ?? []), [phrases.data]);
  return { phrases: map, sections: settings.data?.noteSections };
}

/** A SOAP textarea where a phrase code followed by space ('.fev ') expands in place. */
function SoapTextarea({ field, note, disabled, onChange, phrases }: NoteFieldProps & { field: SoapField; phrases: Map<string, string> }) {
  return (
    <textarea id={field} className={styles.textarea} value={note[field]} disabled={disabled} onChange={(e) => onChange(field, e.target.value)}
      onKeyDown={(e) => {
        if (e.key !== " " || phrases.size === 0) return;
        const el = e.currentTarget;
        if (el.selectionStart !== el.selectionEnd) return;
        const r = expandPhrase(el.value, el.selectionStart, phrases);
        if (!r) return;
        e.preventDefault();
        onChange(field, r.text);
        requestAnimationFrame(() => { el.selectionStart = el.selectionEnd = r.caret; });
      }} />
  );
}

export function ReasonStep({ entry, ctx, onRetry, onNext }: { entry: Row; ctx: ClinicalContext; onRetry: () => void; onNext: () => void }) {
  const t = useTranslations("consult.noteSteps");
  const g = useTranslations("glossary");
  return (
    <>
      <section className={p.card} aria-label={g("soap.presentingComplaint")}>
        <h3 className={p.cardTitle}>{g("soap.presentingComplaint")}</h3>
        {entry.presentingComplaint?.trim()
          ? <p className={p.complaint}>{entry.presentingComplaint}</p>
          : <p className={p.muted}>{t("noReasonWasRecordedAt")}</p>}
      </section>
      <VitalsCard vitals={ctx.vitals} onRetry={onRetry} />
      <div><button type="button" className={p.btn} onClick={onNext}>{t("continueToExamine")}</button></div>
    </>
  );
}

export function ExamineStep({ entry, patient, authedFetch, locked, noteLoaded, onOpenDental, ...f }: NoteFieldProps & {
  entry: Row; patient: PatientDetail | null; authedFetch: AuthedFetch; locked: boolean; noteLoaded: boolean; onOpenDental: () => void;
}) {
  const tn = useTranslations("consult.noteSteps");
  const L = useNoteFieldLabels();
  const aids = useNoteAids();
  const shown = visibleSections(aids.sections, f.note);
  return (
    <>
      {!locked && can("clinical:edit") && noteLoaded && <NoteTemplates authedFetch={authedFetch} patientId={entry.patientId} entryId={entry.id} note={f.note} onSetField={f.onChange} />}
      <div className={`${styles.card} ${styles.cardPad24}`}>
        <h3 className={p.cardTitle}>{tn("consultationNote")}</h3>
        <div className={styles.noteGrid}>
          {(["subjective", "objective"] as const).filter((field) => shown.has(field)).map((field) => (
            <div className={styles.noteField} key={field}>
              <label className={styles.noteLabel} htmlFor={field}>{L[field]}</label>
              <SoapTextarea field={field} note={f.note} disabled={f.disabled} onChange={f.onChange} phrases={aids.phrases} />
            </div>
          ))}
        </div>
      </div>
      <SpecialtySlot patient={patient} onOpenDental={onOpenDental} />
    </>
  );
}

export function AssessStep({ note, disabled, onChange, visit }: NoteFieldProps & { visit: DiagnosisVisit }) {
  const tn = useTranslations("consult.noteSteps");
  const L = useNoteFieldLabels();
  const aids = useNoteAids();
  return (
    <div className={`${styles.card} ${styles.cardPad24}`}>
      <h3 className={p.cardTitle}>{tn("consultationNote")}</h3>
      <div className={styles.noteGrid}>
        {visibleSections(aids.sections, note).has("assessment") && (
          <div className={styles.noteField}>
            <label className={styles.noteLabel} htmlFor="assessment">{L.assessment}</label>
            <SoapTextarea field="assessment" note={note} disabled={disabled} onChange={onChange} phrases={aids.phrases} />
          </div>
        )}
        <div className={styles.noteField}>
          <DiagnosisCombobox key={visit.entryId} visit={visit} value={note.diagnosis} disabled={disabled} inputClassName={styles.input} onChange={(v) => onChange("diagnosis", v)} />
        </div>
      </div>
    </div>
  );
}

/** The Plan step's free-text plan; the prescription card is a separate panel below it. */
export function PlanField({ note, disabled, onChange }: NoteFieldProps) {
  const L = useNoteFieldLabels();
  const aids = useNoteAids();
  if (!visibleSections(aids.sections, note).has("plan")) return null;
  return (
    <div className={`${styles.card} ${styles.cardPad24}`}>
      <div className={styles.noteField}>
        <label className={styles.noteLabel} htmlFor="plan">{L.plan}</label>
        <SoapTextarea field="plan" note={note} disabled={disabled} onChange={onChange} phrases={aids.phrases} />
      </div>
    </div>
  );
}
