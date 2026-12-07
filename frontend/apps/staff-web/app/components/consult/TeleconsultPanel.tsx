"use client";

// CLN-059: the doctor's pre-call checklist and the call controls. Start stays disabled until identity (with an ID type for a first
// consult), consent, modality and the device check are on the checklist; the server refuses the room otherwise (409 CHECKS_INCOMPLETE).
// The video itself runs in the partner's room, opened in its own tab from a 10-minute link.
import { useTranslations } from "next-intl";
import { useCallback, useEffect, useState } from "react";
import { api, reasonText } from "../../lib/api";
import { checksBody, EMPTY, ended, minutes, missingStep, running, type Checklist, type Session } from "../../lib/teleChecklist";
import { Skeleton } from "../ui/StateViews";
import s from "./consultParts.module.css";

const base = (entryId: string) => `/clinical/teleconsults/${entryId}`;

export default function TeleconsultPanel({ entryId, canEdit }: { entryId: string; canEdit: boolean }) {
  const t = useTranslations("consult.teleconsult");
  const [session, setSession] = useState<Session | null>(null);
  const [state, setState] = useState<"loading" | "ok" | "error">("loading");
  const [open, setOpen] = useState(false);
  const [c, setC] = useState<Checklist>(EMPTY);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [link, setLink] = useState<string | null>(null);

  const load = useCallback(async () => {
    try { setSession(await api.get<Session>(base(entryId))); setState("ok"); } catch { setState("error"); }
  }, [entryId]);
  useEffect(() => { void Promise.resolve().then(() => load()); }, [load]);

  const first = session?.firstConsult ?? false;
  const missing = missingStep(c, first);
  const set = (patch: Partial<Checklist>) => setC((p) => ({ ...p, ...patch }));

  async function run(work: () => Promise<void>) {
    if (busy) return;
    setBusy(true); setError(null);
    try { await work(); await load(); } catch (e) { setError(reasonText(e, t("failed"))); } finally { setBusy(false); }
  }

  const start = () => run(async () => {
    await api.put(`${base(entryId)}/checks`, checksBody(c));
    const room = await api.post<{ doctorJoinUrl: string }>(`${base(entryId)}/room`, {});
    window.open(room.doctorJoinUrl, "_blank", "noopener,noreferrer");
  });
  const rejoin = () => run(async () => {
    const room = await api.post<{ doctorJoinUrl: string }>(`${base(entryId)}/room`, {});
    window.open(room.doctorJoinUrl, "_blank", "noopener,noreferrer");
  });
  const end = () => run(async () => { await api.post(`${base(entryId)}/end`, {}); });
  const makeLink = () => run(async () => {
    const r = await api.post<{ path: string }>(`${base(entryId)}/link`, {});
    setLink(r.path); // shortcut: the path on the patient app; sending it by WhatsApp is not built (the teleconsult_join message carries the partner link today)
  });

  return (
    <section className={s.card} aria-label={t("title")}>
      <h3 className={s.cardTitle}>{t("title")}</h3>
      {state === "loading" && <Skeleton />}
      {state === "error" && <p role="alert" className={s.muted}>{t("loadFailed")} <button type="button" className={s.linkBtn} onClick={() => { setState("loading"); void load(); }}>{t("retry")}</button></p>}
      {state === "ok" && ended(session) && (
        <dl className={s.vitalsGrid}>
          <div className={s.vital}><dt>{t("modality")}</dt><dd>{t(`modality_${session!.modality}`)}</dd></div>
          <div className={s.vital}><dt>{t("duration")}</dt><dd>{t("minutes", { n: minutes(session!.durationSeconds) ?? 0 })}</dd></div>
          <div className={s.vital}><dt>{t("endedAt")}</dt><dd>{new Date(session!.endedAt!).toLocaleString()}</dd></div>
        </dl>
      )}
      {state === "ok" && running(session) && canEdit && (
        <div className={s.stack}>
          <p className={s.muted} role="status">{t("running")}</p>
          <div><button type="button" className={s.btn} disabled={busy} onClick={rejoin}>{t("rejoin")}</button>{" "}
            <button type="button" className={s.btnPrimary} disabled={busy} onClick={end}>{t("end")}</button></div>
        </div>
      )}
      {state === "ok" && !ended(session) && !running(session) && canEdit && (!open ? (
        <button type="button" className={s.btn} onClick={() => setOpen(true)}>{t("open")}</button>
      ) : (
        <form className={s.stack} onSubmit={(e) => { e.preventDefault(); if (!missing) void start(); }}>
          <label className={s.field}>{t("identity")}
            <select className={s.input} value={c.identityMethod} onChange={(e) => set({ identityMethod: e.target.value as Checklist["identityMethod"] })}>
              <option value="">{t("choose")}</option>
              <option value="known_patient">{t("identity_known_patient")}</option>
              <option value="photo_id">{t("identity_photo_id")}</option>
              <option value="verbal_demographics">{t("identity_verbal_demographics")}</option>
            </select>
          </label>
          <label className={s.field}>{first ? t("idTypeFirst") : t("idType")}
            <input className={s.input} value={c.idType} maxLength={40} onChange={(e) => set({ idType: e.target.value })} />
          </label>
          <label className={s.field}>{t("consent")}
            <select className={s.input} value={c.consent} onChange={(e) => set({ consent: e.target.value as Checklist["consent"] })}>
              <option value="">{t("choose")}</option>
              <option value="implied_patient_initiated">{t("consent_implied")}</option>
              <option value="explicit">{t("consent_explicit")}</option>
            </select>
          </label>
          <label className={s.field}>{t("modality")}
            <select className={s.input} value={c.modality} onChange={(e) => set({ modality: e.target.value as Checklist["modality"] })}>
              <option value="">{t("choose")}</option>
              <option value="video">{t("modality_video")}</option>
              <option value="audio">{t("modality_audio")}</option>
              <option value="text">{t("modality_text")}</option>
            </select>
          </label>
          <label><input type="checkbox" checked={c.recordingConsent} onChange={(e) => set({ recordingConsent: e.target.checked })} /> {t("recordingConsent")}</label>
          <label><input type="checkbox" checked={c.devicesChecked} onChange={(e) => set({ devicesChecked: e.target.checked })} /> {t("devices")}</label>
          <p className={s.muted}>{t("registrationShown")}</p>
          {missing && <p className={s.muted} role="status">{t(`missing_${missing}`)}</p>}
          {error && <p role="alert" className={s.muted}>{error}</p>}
          <div>
            <button type="submit" className={s.btnPrimary} disabled={busy || missing !== null}>{t("start")}</button>{" "}
            <button type="button" className={s.btn} disabled={busy} onClick={makeLink}>{t("patientLink")}</button>
          </div>
          {link && <p className={s.muted}><bdi dir="ltr">{link}</bdi></p>}
        </form>
      ))}
      {state === "ok" && !session?.exists && !canEdit && <p className={s.muted}>{t("none")}</p>}
    </section>
  );
}
