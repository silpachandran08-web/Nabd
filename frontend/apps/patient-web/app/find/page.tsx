import type { Metadata } from "next";
import { connection } from "next/server";
import FindSearch from "../components/FindSearch";
import { findMessagesFor } from "../lib/findMessages";
import { currentLocale } from "../lib/messages";
import styles from "../components/linkflow.module.css";

export const metadata: Metadata = { title: "Nabd" };

export default async function FindPage() {
  await connection();
  const locale = await currentLocale();
  return <main className={styles.page}><FindSearch messages={findMessagesFor(locale)} locale={locale} /></main>;
}
