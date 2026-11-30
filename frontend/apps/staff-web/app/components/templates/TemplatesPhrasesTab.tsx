"use client";

import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { can } from "../../lib/permissions";
import { api, ApiError } from "../../lib/api";
import { getter, key, prefix } from "../../lib/query";
import { PHRASE_CODE, type PhraseScope, type SmartPhrase } from "../../lib/smartPhrases";
import type { NoteTemplate } from "../consult/noteTemplates";
import p from "../consult/consultParts.module.css";
import styles from "./templates.module.css";

type Draft = { code: string; text: string; scope: PhraseScope };
const SCOPES: { id: PhraseScope; label: string }[] = [{ id: "personal", label: "Personal" }, { id: "clinic", label: "Clinic" }];
const errText = (e: unknown, fallback: string) => (e instanceof ApiError && e.detail) || fallback;

/**
 * CLN-011: note templates and smart phrases, personal and clinic. Clinic items are shared with every doctor; their edit
 * controls are absent without clinical:approve. Templates are written from a visit (Consultation Workspace); here they are
 * listed and removed. Phrases are typed as '.code' + space in a note field.
 */
export default function TemplatesPhrasesTab() {
  const approver = can("clinical:approve");
  const editor = can("clinical:edit");
  const qc = useQueryClient();
  const templates = useQuery({ queryKey: key("note-templates"), queryFn: getter<NoteTemplate[]>("/clinical/note-templates") });
  const phrases = useQuery({ queryKey: key("smart-phrases"), queryFn: getter<{ items: SmartPhrase[] }>("/clinical/smart-phrases") });
  const [draft, setDraft] = useState<Draft | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null);

  async function removeTemplate(t: NoteTemplate) {
    setBusy(true);
    try {
      await api.delete(`/clinical/note-templates/${t.id}`);
      setConfirmDelete(null);
      setMessage({ ok: true, text: `Deleted "${t.name}". Notes already written from it are unchanged.` });
      await qc.invalidateQueries({ queryKey: prefix("note-templates") });
    } catch (e) {
      setMessage({ ok: false, text: errText(e, "Couldn't delete the template. Try again.") });
    } finally {
      setBusy(false);
    }
  }

  async function savePhrase() {
    if (!draft) return;
    const code = draft.code.trim().toLowerCase();
    if (!PHRASE_CODE.test(code)) { setMessage({ ok: false, text: "A code is a dot and 2 to 12 lower-case letters or digits, like .fev" }); return; }
    if (draft.text.trim() === "") { setMessage({ ok: false, text: "Write the text the code expands to." }); return; }
    setBusy(true);
    try {
      await api.put(`/clinical/smart-phrases/${encodeURIComponent(code)}`, { text: draft.text, scope: draft.scope });
      setDraft(null);
      setMessage({ ok: true, text: `Saved ${code}. Type it and a space in a note field to expand it.` });
      await qc.invalidateQueries({ queryKey: prefix("smart-phrases") });
    } catch (e) {
      setMessage({ ok: false, text: errText(e, "Couldn't save the phrase. Try again.") });
    } finally {
      setBusy(false);
    }
  }

  const canEditScope = (scope: PhraseScope | undefined) => (scope ?? "personal") === "personal" ? editor : approver;

  return (
    <div className={styles.unavailable}>
      {message && <div className={`${p.notice} ${message.ok ? p.noticeOk : p.noticeWarn}`} role="status"><span>{message.text}</span></div>}

      <h2 className={styles.unavailableTitle}>Note templates</h2>
      {templates.isPending && <Skeleton rows={2} label="Loading templates" />}
      {templates.isError && <ErrorState message="Couldn't load the note templates." onRetry={() => void templates.refetch()} />}
      {templates.data && templates.data.length === 0 && (
        <EmptyState icon="list" title="No note templates yet" hint="Save a note as a template from the Consultation Workspace." />
      )}
      {templates.data && SCOPES.map(({ id, label }) => {
        const group = templates.data.filter((t) => (t.scope ?? "personal") === id);
        return group.length > 0 && (
          <section key={id} aria-label={`${label} templates`}>
            <h3 className={styles.unavailableTitle}>{label}</h3>
            <ul className={styles.list}>
              {group.map((t) => (
                <li key={t.id} className={styles.row}>
                  <span>{t.name}{t.specialtyCode ? ` · ${t.specialtyCode}` : ""}</span>
                  {canEditScope(t.scope) && (confirmDelete === t.id ? (
                    <span>
                      <button type="button" className={p.btn} disabled={busy} onClick={() => void removeTemplate(t)}>Confirm delete</button>{" "}
                      <button type="button" className={p.btn} onClick={() => setConfirmDelete(null)}>Keep</button>
                    </span>
                  ) : (
                    <button type="button" className={p.btn} onClick={() => setConfirmDelete(t.id)}>Delete</button>
                  ))}
                </li>
              ))}
            </ul>
          </section>
        );
      })}

      <h2 className={styles.unavailableTitle}>Smart phrases</h2>
      <p className={styles.note}>Type a code and a space in a note field to expand it. Your personal phrase wins over a clinic phrase with the same code.</p>
      {editor && !draft && (
        <button type="button" className={p.btn} onClick={() => setDraft({ code: "", text: "", scope: "personal" })}>New phrase</button>
      )}
      {draft && (
        <div role="group" aria-label="Phrase editor" className={styles.unavailable}>
          <label>Code
            <input className={p.input} value={draft.code} maxLength={13} placeholder=".fev" onChange={(e) => setDraft({ ...draft, code: e.target.value })} />
          </label>
          <label>Text
            <textarea className={p.input} value={draft.text} maxLength={2000} rows={3} onChange={(e) => setDraft({ ...draft, text: e.target.value })} />
          </label>
          {approver && (
            <label>Shared with
              <select className={p.input} value={draft.scope} onChange={(e) => setDraft({ ...draft, scope: e.target.value as PhraseScope })}>
                <option value="personal">Only me</option>
                <option value="clinic">Every doctor in the clinic</option>
              </select>
            </label>
          )}
          <span>
            <button type="button" className={p.btnPrimary} disabled={busy} onClick={() => void savePhrase()}>{busy ? "Saving…" : "Save phrase"}</button>{" "}
            <button type="button" className={p.btn} disabled={busy} onClick={() => setDraft(null)}>Cancel</button>
          </span>
        </div>
      )}
      {phrases.isPending && <Skeleton rows={2} label="Loading phrases" />}
      {phrases.isError && <ErrorState message="Couldn't load the smart phrases." onRetry={() => void phrases.refetch()} />}
      {phrases.data && phrases.data.items.length === 0 && <EmptyState icon="list" title="No smart phrases yet" hint="Add one, for example .fev for your fever wording." />}
      {phrases.data && SCOPES.map(({ id, label }) => {
        const group = phrases.data.items.filter((x) => x.scope === id);
        return group.length > 0 && (
          <section key={id} aria-label={`${label} phrases`}>
            <h3 className={styles.unavailableTitle}>{label}</h3>
            <ul className={styles.list}>
              {group.map((x) => (
                <li key={`${x.scope}${x.code}`} className={styles.row}>
                  <span><strong>{x.code}</strong> {x.text}</span>
                  {canEditScope(x.scope) && (
                    <button type="button" className={p.btn} onClick={() => setDraft({ code: x.code, text: x.text, scope: x.scope })}>Edit</button>
                  )}
                </li>
              ))}
            </ul>
          </section>
        );
      })}
    </div>
  );
}
