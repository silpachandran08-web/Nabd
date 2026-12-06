"use client";

import { useCallback, useEffect, useState } from "react";
import { formatDualDate } from "@nabd/i18n";
import { api, errorText } from "../../lib/api";
import styles from "../../(clinic)/setup/setup.module.css";

type Profile = { weekendDays: string[]; fridayBreak?: { from: string; to: string } | null; showHijri: boolean; hijriVariant: string; profileVersion: number; saved: boolean };
const DAYS = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"] as const;
const label = (d: string) => d.charAt(0).toUpperCase() + d.slice(1);

// ADM-029: weekend, Friday (Jumu'ah) break and Hijri display. Controls render only for setup:edit (the server checks again);
// everyone with setup:view sees the saved values. Slots stop being offered on a weekend day on the next request.
export default function CalendarProfileCard({ canEdit, today }: { canEdit: boolean; today: string }) {
  const [saved, setSaved] = useState<Profile | null>(null);
  const [draft, setDraft] = useState<Profile | null>(null);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const p = await api.get<Profile>("/setup/calendar/profile");
      setSaved(p);
      setDraft(p);
      setLoadError(null);
    } catch (e) {
      setLoadError(errorText(e, "Couldn't load the weekend and Hijri settings."));
    }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  if (loadError) return <div role="alert" className={styles.errorState}>{loadError} <button type="button" className={styles.smallBtn} onClick={() => void load()}>Retry</button></div>;
  if (!draft || !saved) return <p role="status">Loading weekend and Hijri settings...</p>;

  const toggle = (d: string) => setDraft({ ...draft, weekendDays: draft.weekendDays.includes(d) ? draft.weekendDays.filter((x) => x !== d) : [...draft.weekendDays, d] });
  const dirty = JSON.stringify([draft.weekendDays, draft.fridayBreak ?? null, draft.showHijri]) !== JSON.stringify([saved.weekendDays, saved.fridayBreak ?? null, saved.showHijri]);
  const save = async () => {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      const p = await api.put<Profile>("/setup/calendar/profile", { weekendDays: draft.weekendDays, fridayBreak: draft.fridayBreak ?? undefined, showHijri: draft.showHijri });
      setSaved(p);
      setDraft(p);
      setMsg("Saved. Booking slots follow the new weekend now.");
    } catch (e) {
      setError(errorText(e, "Couldn't save the weekend and Hijri settings."));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section aria-label="Weekend and Hijri dates">
      <h3 className={styles.cardTitle}>Weekend and Hijri dates</h3>
      {!saved.saved && <p>These are the defaults for your region. Save to make them your clinic&apos;s own.</p>}
      {error && <div role="alert" className={styles.errorState}>{error}</div>}
      {msg && <div role="status">{msg}</div>}
      {canEdit ? (
        <>
          <fieldset className={styles.field}>
            <legend className={styles.label}>Weekend (no slots are offered; up to three days)</legend>
            {DAYS.map((d) => (
              <label key={d} className={styles.label}>
                <input type="checkbox" checked={draft.weekendDays.includes(d)} disabled={!draft.weekendDays.includes(d) && draft.weekendDays.length >= 3} onChange={() => toggle(d)} /> {label(d)}
              </label>
            ))}
          </fieldset>
          <div className={styles.field}>
            <label className={styles.label}>
              <input type="checkbox" checked={!!draft.fridayBreak} onChange={(e) => setDraft({ ...draft, fridayBreak: e.target.checked ? { from: "11:30", to: "13:30" } : null })} /> Friday break for Jumu&apos;ah (no slots in this window)
            </label>
            {draft.fridayBreak && (
              <div className={styles.row}>
                <input aria-label="Friday break from" type="time" className={styles.input} value={draft.fridayBreak.from} onChange={(e) => setDraft({ ...draft, fridayBreak: { from: e.target.value, to: draft.fridayBreak!.to } })} />
                <input aria-label="Friday break to" type="time" className={styles.input} value={draft.fridayBreak.to} onChange={(e) => setDraft({ ...draft, fridayBreak: { from: draft.fridayBreak!.from, to: e.target.value } })} />
              </div>
            )}
          </div>
          <div className={styles.field}>
            <label className={styles.label}>
              <input type="checkbox" checked={draft.showHijri} onChange={(e) => setDraft({ ...draft, showHijri: e.target.checked })} /> Show the Hijri date beside the Gregorian date on invoices and package messages
            </label>
          </div>
          <div className={styles.actions}><button type="button" className={styles.btnPrimary} disabled={busy || !dirty} onClick={() => void save()}>{busy ? "Saving..." : "Save"}</button></div>
        </>
      ) : (
        <ul>
          <li>Weekend: {saved.weekendDays.length ? saved.weekendDays.map(label).join(", ") : "none"}</li>
          <li>Friday break: {saved.fridayBreak ? `${saved.fridayBreak.from} to ${saved.fridayBreak.to}` : "none"}</li>
          <li>Hijri dates: {saved.showHijri ? "shown" : "hidden"}</li>
        </ul>
      )}
      <p data-testid="hijri-sample">Sample: {formatDualDate(today, { showHijri: draft.showHijri })}</p>
      <p>Hijri dates follow the Umm al-Qura calendar. In months fixed by moon sighting a date can differ by one day.</p>
    </section>
  );
}
