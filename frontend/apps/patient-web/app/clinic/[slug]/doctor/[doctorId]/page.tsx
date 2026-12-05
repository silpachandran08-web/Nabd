import { connection } from "next/server";
import BookDoctor from "../../../../components/BookDoctor";
import { UUID_RE } from "../../../../lib/findApi";
import { findMessagesFor } from "../../../../lib/findMessages";
import { currentLocale } from "../../../../lib/messages";
import styles from "../../../../components/linkflow.module.css";
import { loadSite } from "../../../../lib/findServer";

export default async function DoctorPage({ params }: { params: Promise<{ slug: string; doctorId: string }> }) {
  await connection();
  const { slug, doctorId } = await params;
  const locale = await currentLocale();
  const m = findMessagesFor(locale);
  const site = UUID_RE.test(doctorId) ? await loadSite(slug) : null;
  const doctor = site?.doctors.find((d) => d.doctorId === doctorId);
  if (!site || !doctor) return <main className={styles.page}><p className={styles.muted}>{m.findUnavailable}</p></main>;
  const today = new Intl.DateTimeFormat("en-CA", { timeZone: site.timeZone }).format(new Date()); // YYYY-MM-DD in the clinic's zone
  return (
    <main className={styles.page}>
      <p className={styles.clinic}>{site.clinicName}</p>
      <BookDoctor slug={slug} doctorId={doctorId} doctorName={doctor.name} timeZone={site.timeZone} messages={m} locale={locale} today={today} />
    </main>
  );
}
