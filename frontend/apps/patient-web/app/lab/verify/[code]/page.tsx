import type { Metadata } from "next";
import { connection } from "next/server";
import LabVerifyView from "../../../components/LabVerifyView";
import { isLabCode } from "../../../lib/labVerify";
import { currentLocale, messagesFor } from "../../../lib/messages";

export const metadata: Metadata = { title: "Nabd" };

/** PHL-049: where a scanned lab report QR lands. A malformed code reads like an unknown one, without a call. */
export default async function LabVerifyPage({ params }: { params: Promise<{ code: string }> }) {
  await connection();
  const { code } = await params;
  const locale = await currentLocale();
  return <LabVerifyView code={isLabCode(code) ? code : null} messages={messagesFor(locale)} locale={locale} />;
}
