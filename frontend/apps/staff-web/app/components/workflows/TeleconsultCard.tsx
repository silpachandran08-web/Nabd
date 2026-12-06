"use client";

// CLN-058 (owner.workflows): the clinic's video-consultation switch (off by default; the owner ticks the telemedicine obligations) and each
// doctor's fee and visit length. Rendered only for the owner with setup:edit and only when the plan has the module (absent, never disabled).
import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "../../(clinic)/setup/setup.module.css";
import w from "./workflows.module.css";
import { ErrorState, Skeleton } from "../ui/StateViews";
import { api, reasonText } from "../../lib/api";
import { doctorProblem, switchProblem, toForm, toRequest, type DoctorForm, type TeleSettings } from "../../lib/teleconsult";

type Charge = { code: string; name: string; active: boolean };

export default function TeleconsultCard() {
  const t = useTranslations("queue.teleconsult");
  const [s, setS] = useState<TeleSettings | null>(null);
  const [charges, setCharges] = useState<Charge[]>([]);
  const [forms, setForms] = useState<Record<string, DoctorForm>>({});
  const [ack, setAck] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    try {
      const [view, list] = await Promise.all([api.get<TeleSettings>("/teleconsult/settings"), api.get<Charge[]>("/setup/charges").catch(() => [] as Charge[])]);
      setS(view); setCharges(list.filter((c) => c.active));
      setForms(Object.fromEntries(view.doctors.map((d) => [d.doctorId, toForm(d)])));
      setError(null);
    } catch (e) { setError(reasonText(e, t("loadError"))); }
  }, [t]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, [load]);

  if (error && !s) return <div className={styles.card}><ErrorState message={error} onRetry={() => void load()} /></div>;
  if (!s) return <div className={styles.card}><Skeleton rows={3} label={t("loading")} /></div>;
  if (!s.entitled) return null; // the plan has no video module: nothing to configure

  async function flip(next: boolean) {
    if (switchProblem(next, ack)) return;
    setBusy(true); setMsg(null);
    try {
      await api.put("/teleconsult/settings", { enabled: next, acknowledged: next });
      setMsg({ ok: true, text: next ? t("switchedOn") : t("switchedOff") });
      await load();
    } catch (e) { setMsg({ ok: false, text: reasonText(e, t("saveError")) }); } finally { setBusy(false); }
  }

  async function saveDoctor(id: string) {
    const f = forms[id];
    if (!f || doctorProblem(f)) return;
    setBusy(true); setMsg(null);
    try {
      await api.put(`/doctors/${id}/teleconsult`, toRequest(f));
      setMsg({ ok: true, text: t("doctorSaved") });
      await load();
    } catch (e) { setMsg({ ok: false, text: reasonText(e, t("saveError")) }); } finally { setBusy(false); }
  }

  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.subtitle}>{t("intro")}</p>
      {msg && <div className={msg.ok ? styles.card : styles.errorState} role={msg.ok ? "status" : "alert"}>{msg.text}</div>}
      {!s.enabled && (
        <label className={w.check}>
          <input type="checkbox" checked={ack} onChange={(e) => setAck(e.target.checked)} /> {t("ack")}
        </label>
      )}
      <div className={w.actionsWrap}>
        <button type="button" className={`${styles.btnPrimary} ${w.tap}`} disabled={busy || (!s.enabled && !ack)} onClick={() => void flip(!s.enabled)}>
          {s.enabled ? t("switchOff") : t("switchOn")}
        </button>
      </div>
      {s.enabled && (
        s.doctors.length === 0 ? <p className={styles.hint}>{t("noDoctors")}</p> : (
          <div className={w.grid}>
            {s.doctors.map((d) => {
              const f = forms[d.doctorId] ?? toForm(d);
              const problem = doctorProblem(f);
              const set = (patch: Partial<DoctorForm>) => setForms({ ...forms, [d.doctorId]: { ...f, ...patch } });
              return (
                <fieldset key={d.doctorId} className={styles.field}>
                  <legend className={styles.label}>{d.name}</legend>
                  <label className={w.check}><input type="checkbox" checked={f.enabled} onChange={(e) => set({ enabled: e.target.checked })} /> {t("offerVideo")}</label>
                  {f.enabled && (
                    <>
                      <label className={styles.label} htmlFor={`tc-fee-${d.doctorId}`}>{t("feeCharge")}</label>
                      <select id={`tc-fee-${d.doctorId}`} className={`${styles.input} ${w.tap}`} value={f.feeChargeCode} onChange={(e) => set({ feeChargeCode: e.target.value })}>
                        <option value="">{t("chooseCharge")}</option>
                        {charges.map((c) => <option key={c.code} value={c.code}>{c.name} ({c.code})</option>)}
                      </select>
                      <label className={styles.label} htmlFor={`tc-min-${d.doctorId}`}>{t("minutes")}</label>
                      <input id={`tc-min-${d.doctorId}`} type="number" inputMode="numeric" min={5} max={120} className={`${styles.input} ${w.tap}`} value={f.slotMinutes} onChange={(e) => set({ slotMinutes: e.target.value })} />
                    </>
                  )}
                  {problem && <p className={styles.errorState} role="alert">{t(`problem.${problem}`)}</p>}
                  <button type="button" className={`${styles.btn} ${w.tap}`} disabled={busy || !!problem} onClick={() => void saveDoctor(d.doctorId)}>{t("save")}</button>
                </fieldset>
              );
            })}
          </div>
        )
      )}
    </div>
  );
}
