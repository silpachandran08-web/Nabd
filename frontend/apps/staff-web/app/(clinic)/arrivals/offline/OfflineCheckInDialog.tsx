"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import Dialog from "../../../components/ui/Dialog";
import { can } from "../../../lib/permissions";
import styles from "../../../components/arrivals/checkin.module.css";
import type { useOfflineDesk } from "./useOfflineDesk";

type Desk = ReturnType<typeof useOfflineDesk>;

/** Offline check-in from the cached copy of today's bookings, or (with patients:create) a new adult walk-in. Ends on a provisional slip. */
export default function OfflineCheckInDialog({ desk, onClose }: { desk: Desk; onClose: () => void }) {
  const t = useTranslations("arrivals.offline");
  const [mode, setMode] = useState<"booked" | "walkin">("booked");
  const [token, setToken] = useState<{ token: string; name: string } | null>(null);
  const [name, setName] = useState(""); const [phone, setPhone] = useState(""); const [age, setAge] = useState("");
  const [gender, setGender] = useState("female"); const [doctorId, setDoctorId] = useState(desk.copy?.doctors[0]?.id ?? "");
  const [err, setErr] = useState<string | null>(null);
  const canWalkIn = can("patients:create");
  const appts = (desk.copy?.appointments ?? []).filter((a) => !desk.queuedAppointmentIds.has(a.id));

  if (token) return (
    <Dialog title={t("slipTitle")} onClose={onClose}>
      <div className={styles.result}>
        <div className={styles.tokenLabel}>{t("provisionalToken")}</div>
        <div className={styles.tokenNumber}>{token.token}</div>
        <div className={styles.patient}>{token.name}</div>
        <p className={styles.note}>{t("slipNote")}</p>
      </div>
      <div className={styles.actions}><button type="button" className={styles.primaryBtn} onClick={onClose}>{t("done")}</button></div>
    </Dialog>
  );

  const submitWalkIn = () => {
    const years = Number(age);
    if (!name.trim() || !/^\+?[0-9 ()-]{7,20}$/.test(phone.trim()) || !Number.isInteger(years) || years < 19 || years > 120 || !doctorId) { setErr(t("walkInInvalid")); return; }
    const tk = desk.checkInWalkIn({ name, phone, ageYears: years, gender, doctorId });
    if (tk) setToken({ token: tk, name: name.trim() }); else setErr(t("notReady"));
  };

  return (
    <Dialog title={t("dialogTitle")} onClose={onClose}>
      {!desk.copy ? <p className={styles.sub}>{t("noCopy")}</p> : (
        <>
          <p className={styles.sub}>{t("dialogHint")}</p>
          {canWalkIn && (
            <div className={styles.field}>
              <button type="button" className={mode === "booked" ? styles.primaryBtn : styles.secondaryBtn} onClick={() => setMode("booked")}>{t("booked")}</button>{" "}
              <button type="button" className={mode === "walkin" ? styles.primaryBtn : styles.secondaryBtn} onClick={() => setMode("walkin")}>{t("walkIn")}</button>
            </div>
          )}
          {mode === "booked" ? (
            appts.length === 0 ? <p className={styles.sub}>{t("noBookings")}</p> : (
              <ul style={{ listStyle: "none", margin: 0, padding: 0 }}>
                {appts.map((a) => (
                  <li key={a.id} className={styles.field} style={{ display: "flex", justifyContent: "space-between", gap: "var(--nb-space-8)", alignItems: "center" }}>
                    <span>{a.patientName || t("unnamed")} · {a.doctorName} · {new Date(a.startTime).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}</span>
                    <button type="button" className={styles.primaryBtn} onClick={() => { const tk = desk.checkInBooked(a); if (tk) setToken({ token: tk, name: a.patientName }); else setErr(t("notReady")); }}>{t("checkInOne")}</button>
                  </li>
                ))}
              </ul>
            )
          ) : (
            <div>
              <div className={styles.field}><label className={styles.label} htmlFor="ofl-name">{t("name")}</label><input id="ofl-name" className={styles.select} value={name} onChange={(e) => setName(e.target.value)} /></div>
              <div className={styles.field}><label className={styles.label} htmlFor="ofl-phone">{t("phone")}</label><input id="ofl-phone" className={styles.select} inputMode="tel" value={phone} onChange={(e) => setPhone(e.target.value)} /></div>
              <div className={styles.field}><label className={styles.label} htmlFor="ofl-age">{t("age")}</label><input id="ofl-age" className={styles.select} inputMode="numeric" value={age} onChange={(e) => setAge(e.target.value)} /></div>
              <div className={styles.field}><label className={styles.label} htmlFor="ofl-gender">{t("gender")}</label>
                <select id="ofl-gender" className={styles.select} value={gender} onChange={(e) => setGender(e.target.value)}><option value="female">{t("female")}</option><option value="male">{t("male")}</option><option value="other">{t("other")}</option></select></div>
              <div className={styles.field}><label className={styles.label} htmlFor="ofl-doc">{t("doctor")}</label>
                <select id="ofl-doc" className={styles.select} value={doctorId} onChange={(e) => setDoctorId(e.target.value)}>{(desk.copy?.doctors ?? []).map((d) => <option key={d.id} value={d.id}>{d.name}</option>)}</select></div>
              <div className={styles.actions}><button type="button" className={styles.primaryBtn} onClick={submitWalkIn}>{t("checkInOne")}</button></div>
            </div>
          )}
        </>
      )}
      {err && <div className={styles.error} role="alert">{err}</div>}
    </Dialog>
  );
}
