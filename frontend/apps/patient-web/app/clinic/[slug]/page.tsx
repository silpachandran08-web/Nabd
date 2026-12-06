import Link from "next/link";
import { connection } from "next/server";
import { loadSite } from "../../lib/findServer";
import { findMessagesFor } from "../../lib/findMessages";
import { currentLocale } from "../../lib/messages";
import styles from "../../components/linkflow.module.css";

export default async function ClinicPage({ params }: { params: Promise<{ slug: string }> }) {
  await connection();
  const { slug } = await params;
  const m = findMessagesFor(await currentLocale());
  const site = await loadSite(slug);
  if (!site) return <main className={styles.page}><p className={styles.muted}>{m.findUnavailable}</p></main>;
  return (
    <main className={styles.page}>
      <section className={styles.card}>
        <h1 className={styles.h1}>{site.clinicName}</h1>
        {site.introText ? <p className={styles.muted}>{site.introText}</p> : null}
        <h2 className={styles.clinic}>{m.clinicDoctors}</h2>
        {site.doctors.length === 0 ? <p className={styles.muted}>{m.clinicNoDoctors}</p> : (
          <ul className={styles.list}>
            {site.doctors.map((d) => <li key={d.doctorId} className={styles.row}><strong>{d.name}</strong><Link className={styles.btn} href={`/clinic/${slug}/doctor/${d.doctorId}`}>{m.findBook}</Link></li>)}
          </ul>
        )}
      </section>
    </main>
  );
}
