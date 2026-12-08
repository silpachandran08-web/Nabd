import type { Metadata } from "next";
import { connection } from "next/server";
import TeleJoinView from "../../components/TeleJoinView";
import { isTeleToken } from "../../lib/teleJoin";
import { currentLocale, messagesFor } from "../../lib/messages";

export const metadata: Metadata = { title: "Nabd", referrer: "no-referrer" };

/** CLN-059: where the WhatsApp link to a video consultation lands. A malformed token reads like an old link, without a call. */
export default async function TelePage({ params }: { params: Promise<{ token: string }> }) {
  await connection();
  const { token } = await params;
  const locale = await currentLocale();
  return <TeleJoinView token={isTeleToken(token) ? token : null} messages={messagesFor(locale)} locale={locale} />;
}
