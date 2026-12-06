"use client";

// CLN-058 (doctor.tele): today's video visits of the signed-in doctor. Same data and same list as My Day (appointments of today); a held
// slot shows "Awaiting payment" until the patient pays. Joining details are sent to the patient by the clinic's video partner, not shown here.
import { useTranslations } from "next-intl";
import styles from "./myDay.module.css";
import AccessGate from "../ui/AccessGate";
import Icon from "../ui/Icon";
import StatusPill from "../ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { useMyDay } from "./useMyDay";
import { formatClinicTime } from "../../lib/clinicTime";
import { videoState, videoVisits } from "../../lib/teleconsult";

export default function TeleconsultVisits() {
  return (
    <AccessGate permission="clinical:edit" surface="video consultations">
      <Screen />
    </AccessGate>
  );
}

function Screen() {
  const t = useTranslations("queue.teleconsult");
  const { data, loading, error, reload } = useMyDay();
  const part = data?.appointments;
  const visits = part?.state === "ok" ? videoVisits(part.data.data) : [];
  return (
    <main className={styles.page}>
      <header className={styles.header}>
        <div>
          <h1 className={styles.title}>{t("visitsTitle")}</h1>
          <p className={styles.subtitle}>{t("visitsSubtitle")}</p>
        </div>
        <button type="button" className={styles.refresh} onClick={() => void reload()} aria-label={t("refresh")}>
          <Icon name="refresh" size={14} /> {t("refresh")}
        </button>
      </header>
      {loading && !data ? <Skeleton rows={4} label={t("loading")} />
        : error ? <ErrorState message={error} onRetry={() => void reload()} />
        : part?.state === "unavailable" ? <ErrorState message={t("visitsError")} onRetry={() => void reload()} />
        : visits.length === 0 ? <section className={styles.card}><EmptyState icon="video" title={t("visitsEmpty")} hint={t("visitsEmptyHint")} /></section>
        : (
          <section className={styles.card} aria-label={t("visitsTitle")}>
            <ul className={styles.list}>
              {visits.map((a) => (
                <li key={a.id} className={styles.drow}>
                  <span className={styles.time}>{formatClinicTime(a.startTime)}</span>
                  <span className={styles.qmain}><span className={styles.qname}><Icon name="video" size={14} label={t("videoLabel")} /> {data?.patientNames[a.patientId] ?? t("patient")}</span></span>
                  {videoState(a) === "awaitingPayment" ? <StatusPill tone="warn" label={t("awaitingPayment")} /> : <StatusPill tone="ok" label={t("booked")} />}
                </li>
              ))}
            </ul>
          </section>
        )}
    </main>
  );
}
