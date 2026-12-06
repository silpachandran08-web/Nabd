import type { Metadata } from "next";
import { connection } from "next/server";
import MyBookings from "../../components/MyBookings";
import { EDGE_BASE } from "../../lib/meApi";
import { currentLocale, messagesFor } from "../../lib/messages";
import me from "@nabd/i18n/messages/en/patient-me.json";

export const metadata: Metadata = { title: "Nabd" };
const SLUG = /^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$/;

/** ACC-048: /my/<clinic slug>. The slug is the clinic's public page name (no PHI). An unknown or malformed slug reads as "open the link from your clinic". */
export default async function MyPage({ params }: { params: Promise<{ slug: string }> }) {
  await connection();
  const { slug } = await params;
  const locale = await currentLocale();
  // shortcut: the my-bookings strings exist in English only until the catalogue review translates them; other languages fall back to English for these keys.
  const messages = { ...messagesFor(locale), ...me };
  let site: { clinicName: string; timeZone: string } | null = null;
  if (SLUG.test(slug)) {
    try {
      const r = await fetch(`${EDGE_BASE}/sites/${slug}`, { cache: "no-store", signal: AbortSignal.timeout(8000) });
      if (r.ok) site = (await r.json()) as { clinicName: string; timeZone: string };
    } catch { /* shown as the generic page below */ }
  }
  if (!site) return (<main style={{ padding: "1rem" }}><h1>{messages.landingTitle}</h1><p>{messages.landingHint}</p></main>);
  return <MyBookings slug={slug} clinic={site.clinicName} timeZone={site.timeZone} messages={messages} locale={locale} />;
}
