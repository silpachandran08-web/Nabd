"use client";

import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useLocale, useTranslations } from "next-intl";
import { useRef, useState } from "react";
import type { StaffOption } from "@nabd/api-client/types";
import Dialog from "../../components/ui/Dialog";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import { ApiError, api, intentKeys } from "../../lib/api";
import { key as queryKey } from "../../lib/query";
import { useClinicTimeZone } from "../../lib/useClinicTimeZone";
import s from "./library.module.css";

// ADM-051: "Schedule & deliver". The caller renders this only with reports:export (absent otherwise). Staff get a WhatsApp secure
// link to a PDF; an email recipient (the accountant) gets a link to an Excel file with patient names masked. A failed delivery
// (an email that failed its 3 retries) shows as the owner's alert at the top: GET /v1/reports/schedules lastRun.failedDeliveries.
type Summary = {
  scheduleId: string; reportId: string; frequency: "daily" | "weekly" | "monthly"; time: string; dayOfWeek: number | null; dayOfMonth: number | null;
  recipients: number; nextRunAt: string; lastRun: { at: string; status: "sent" | "pending" | "failed"; deliveries: number; failedDeliveries: number } | null;
};
type Freq = Summary["frequency"];
const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
// ADM-051-D4: the on-screen period as a rolling window ending on each run day (the API takes days, at most 92; branch = the clinic)
type Filters = { days: number };

export default function ScheduleDeliver({ reportId, filters, reportTitle }: { reportId: string; filters: Filters; reportTitle: (id: string) => string }) {
  const t = useTranslations("shell.reportsLibrary");
  const locale = useLocale();
  const tz = useClinicTimeZone();
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const list = useQuery({ queryKey: queryKey("report-schedules", {}), queryFn: ({ signal }) => api.get<Summary[]>("/reports/schedules", { signal }), staleTime: 30_000 });
  const failed = (list.data ?? []).filter((x) => (x.lastRun?.failedDeliveries ?? 0) > 0);
  const when = (iso: string) => new Date(iso).toLocaleString(locale, { dateStyle: "medium", timeStyle: "short", ...(tz ? { timeZone: tz } : {}) });

  return (
    <>
      {failed.length > 0 && (
        <p className={s.problem} role="alert">{t("schedFailedBanner", { reports: failed.map((x) => reportTitle(x.reportId)).join(", ") })}</p>
      )}
      <button type="button" className={s.btn} onClick={() => setOpen(true)}>{t("schedOpen")}</button>
      {open && (
        <Dialog title={t("schedTitle")} size="drawer" onClose={() => setOpen(false)}>
          <ScheduleForm reportId={reportId} filters={filters} reportName={reportTitle(reportId)} onSaved={() => void qc.invalidateQueries({ queryKey: queryKey("report-schedules", {}) })} />
          <h3 className={s.eyebrow}>{t("schedListTitle")}</h3>
          {list.isPending ? <Skeleton rows={3} label={t("loading")} />
            : list.isError ? <ErrorState message={t("schedListFailed")} onRetry={() => void list.refetch()} retryLabel={t("retry")} />
            : list.data.length === 0 ? <EmptyState title={t("schedEmpty")} />
            : (
              <ul className={s.schedList}>
                {list.data.map((x) => (
                  <li key={x.scheduleId} className={s.note}>
                    <strong>{reportTitle(x.reportId)}</strong>{" · "}{t(`schedFreq_${x.frequency}`)} {x.time}{" · "}{t("schedNext", { time: when(x.nextRunAt) })}
                    {x.lastRun && <> {" · "}{t(`schedLast_${x.lastRun.status}`, { time: when(x.lastRun.at), failed: x.lastRun.failedDeliveries })}</>}
                  </li>
                ))}
              </ul>
            )}
        </Dialog>
      )}
    </>
  );
}

function ScheduleForm({ reportId, filters, reportName, onSaved }: { reportId: string; filters: Filters; reportName: string; onSaved: () => void }) {
  const t = useTranslations("shell.reportsLibrary");
  const keys = useRef(intentKeys()); // a retry after a timeout reuses the key; a changed form gets a new one
  const roster = useQuery({ queryKey: queryKey("staff-roster", {}), queryFn: ({ signal }) => api.get<StaffOption[]>("/staff/roster", { signal }), staleTime: 60_000 });
  const [frequency, setFrequency] = useState<Freq>("daily");
  const [time, setTime] = useState("21:30");
  const [dayOfWeek, setDayOfWeek] = useState(1);
  const [dayOfMonth, setDayOfMonth] = useState(1);
  const [staff, setStaff] = useState<string[]>([]);
  const [emails, setEmails] = useState("");
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);

  const emailList = emails.split(/[\s,;]+/).map((e) => e.trim()).filter(Boolean);
  const badEmail = emailList.find((e) => !EMAIL.test(e));
  const none = staff.length === 0 && emailList.length === 0;

  async function save(e: React.FormEvent) {
    e.preventDefault();
    if (busy || none || badEmail) return;
    const body = {
      reportId, filters, frequency, time,
      ...(frequency === "weekly" ? { dayOfWeek } : {}), ...(frequency === "monthly" ? { dayOfMonth } : {}),
      recipients: [...staff.map((staffId) => ({ staffId, channel: "whatsapp" })), ...emailList.map((email) => ({ email, channel: "email" }))],
    };
    setBusy(true);
    setMsg(null);
    try {
      await api.post("/reports/schedules", body, { idempotencyKey: keys.current.get("schedule", body) });
      keys.current.done("schedule");
      setMsg({ ok: true, text: t("schedSaved") });
      setStaff([]);
      setEmails("");
      onSaved();
    } catch (err) {
      setMsg({ ok: false, text: t(err instanceof ApiError && err.status === 422 ? "schedNotAllowed" : err instanceof ApiError && err.status === 400 ? "schedInvalid" : "schedFailed") });
    } finally {
      setBusy(false);
    }
  }

  return (
    <form className={s.schedForm} onSubmit={save}>
      <p className={s.note}>{t("schedIntro", { report: reportName })}</p>
      <label className={s.field}>{t("schedFrequency")}
        <select className={s.date} value={frequency} onChange={(e) => setFrequency(e.target.value as Freq)}>
          {(["daily", "weekly", "monthly"] as const).map((f) => <option key={f} value={f}>{t(`schedFreq_${f}`)}</option>)}
        </select>
      </label>
      {frequency === "weekly" && (
        <label className={s.field}>{t("schedDayOfWeek")}
          <select className={s.date} value={dayOfWeek} onChange={(e) => setDayOfWeek(Number(e.target.value))}>
            {[1, 2, 3, 4, 5, 6, 7].map((d) => <option key={d} value={d}>{t(`schedDow_${d}`)}</option>)}
          </select>
        </label>
      )}
      {frequency === "monthly" && (
        <label className={s.field}>{t("schedDayOfMonth")}
          <select className={s.date} value={dayOfMonth} onChange={(e) => setDayOfMonth(Number(e.target.value))}>
            {Array.from({ length: 31 }, (_, i) => i + 1).map((d) => <option key={d} value={d}>{d}</option>)}
          </select>
        </label>
      )}
      {frequency === "monthly" && dayOfMonth > 28 && <p className={s.note}>{t("schedShortMonth")}</p>}
      <label className={s.field}>{t("schedTime")}
        <input type="time" className={s.date} value={time} required onChange={(e) => e.target.value && setTime(e.target.value)} />
      </label>

      <fieldset className={s.schedSet}>
        <legend className={s.field}>{t("schedStaff")}</legend>
        {roster.isPending ? <Skeleton rows={2} label={t("loading")} />
          : roster.isError ? <ErrorState message={t("schedStaffFailed")} onRetry={() => void roster.refetch()} retryLabel={t("retry")} />
          : roster.data.length === 0 ? <p className={s.note}>{t("schedStaffEmpty")}</p>
          : roster.data.map((m) => (
            <label key={m.id} className={s.schedCheck}>
              <input type="checkbox" checked={staff.includes(m.id)}
                onChange={(e) => setStaff((cur) => (e.target.checked ? [...cur, m.id] : cur.filter((x) => x !== m.id)))} />
              {m.name}
            </label>
          ))}
      </fieldset>
      <label className={s.field}>{t("schedEmails")}
        <input type="text" inputMode="email" className={s.date} value={emails} dir="ltr" onChange={(e) => setEmails(e.target.value)} placeholder="accounts@example.com" />
      </label>
      <p className={s.note}>{t("schedEmailNote")}</p>
      {badEmail && <p className={s.problem} role="alert">{t("schedBadEmail")}</p>}
      {msg && <p className={msg.ok ? s.note : s.problem} role={msg.ok ? "status" : "alert"}>{msg.text}</p>}
      <div className={s.btns}>
        <button type="submit" className={s.btn} disabled={busy || none || !!badEmail}>{busy ? t("schedSaving") : t("schedSave")}</button>
      </div>
    </form>
  );
}
