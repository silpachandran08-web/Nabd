"use client";

import { useEffect, useState, type FormEvent } from "react";
import { useTranslations } from "next-intl";
import styles from "./account.module.css";
import { api, reasonText } from "../../lib/api";
import { useDebounced } from "../../lib/query";
import SupportAccessNotice from "./SupportAccessNotice";

type Preview = { redactionCount: number; subject: string; description: string };

// PLT-057: any staff member can ask Nabd support for help. While they type, the server says what it would remove
// (phone numbers, IDs, MRNs, patient names) so they can take it out themselves; what is stored is always the cleaned text.
export default function SupportTicketCard() {
  const t = useTranslations("common.supportTicket");
  const [subject, setSubject] = useState("");
  const [description, setDescription] = useState("");
  const [priority, setPriority] = useState("normal");
  const [preview, setPreview] = useState<{ for: string; value: Preview } | null>(null);
  const [previewFailed, setPreviewFailed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sent, setSent] = useState(false);

  const typed = useDebounced(JSON.stringify([subject, description]), 400);
  useEffect(() => {
    const [s, d] = JSON.parse(typed) as [string, string];
    if (!s.trim() || !d.trim()) return;
    let cancelled = false;
    api.post<Preview>("/support/tickets/redaction-preview", { subject: s, description: d })
      .then((value) => { if (!cancelled) { setPreview({ for: typed, value }); setPreviewFailed(false); } })
      .catch(() => { if (!cancelled) setPreviewFailed(true); }); // a failed preview never blocks sending: the server redacts anyway
    return () => { cancelled = true; };
  }, [typed]);

  const warning = preview && preview.for === typed && preview.value.redactionCount > 0 ? preview.value.redactionCount : 0;

  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await api.post("/support/tickets", { subject: subject.trim(), description: description.trim(), priority });
      setSent(true);
      setSubject("");
      setDescription("");
    } catch (err) {
      setError(reasonText(err, t("failed")));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <h2 className={styles.sectionTitle}>{t("title")}</h2>
      <form className={styles.card} onSubmit={submit}>
        <p className={styles.muted}>{t("hint")}</p>
        <SupportAccessNotice />
        {error && <div className={styles.formError} role="alert">{error}</div>}
        {sent && <p className={styles.muted} role="status">{t("sent")}</p>}
        <div className={styles.field}>
          <label className={styles.label} htmlFor="ticketSubject">{t("subject")}</label>
          <input id="ticketSubject" className={styles.input} maxLength={200} required value={subject}
            onChange={(e) => { setSubject(e.target.value); setSent(false); }} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="ticketDescription">{t("description")}</label>
          <textarea id="ticketDescription" className={styles.textarea} maxLength={4000} required value={description}
            onChange={(e) => { setDescription(e.target.value); setSent(false); }} />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="ticketPriority">{t("priority")}</label>
          <select id="ticketPriority" className={styles.input} value={priority} onChange={(e) => setPriority(e.target.value)}>
            {["low", "normal", "high", "urgent"].map((p) => <option key={p} value={p}>{t(`priorities.${p}`)}</option>)}
          </select>
        </div>
        {warning > 0 && <div className={styles.formError} role="status">{t("warning", { count: warning })}</div>}
        {previewFailed && <p className={styles.muted}>{t("previewFailed")}</p>}
        <button className={styles.btnPrimary} type="submit" disabled={busy || !subject.trim() || !description.trim()}>
          {busy ? t("sending") : t("send")}
        </button>
      </form>
    </>
  );
}
