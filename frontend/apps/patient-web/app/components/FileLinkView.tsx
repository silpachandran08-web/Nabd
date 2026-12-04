"use client";

import type { T } from "./util";
import styles from "./linkflow.module.css";

/** IDC-015: the file behind a Core link (Rx, invoice, report). The signed URL lives 60 s: the button opens it in a new tab, no referrer, and nothing is stored. */
export default function FileLinkView({ url, t }: { url: string; t: T }) {
  return (
    <section className={styles.card}>
      <h1 className={styles.h1}>{t("docTitle")}</h1>
      <a className={styles.btn} href={url} target="_blank" rel="noopener noreferrer">{t("docOpen")}</a>
    </section>
  );
}
