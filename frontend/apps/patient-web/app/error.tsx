"use client";

import { useEffect, useState } from "react";
import styles from "./components/linkflow.module.css";
import { errorLocale, loadErrorCopy, type ErrorCopy } from "./lib/errorCopy";

// P-08: a page that throws keeps the patient's layout and language; the error itself is never shown (it may carry PHI).
export default function PatientError({ reset }: { error: Error & { digest?: string }; reset: () => void }) {
  const [m, setM] = useState<ErrorCopy | null>(null);
  useEffect(() => { void loadErrorCopy(errorLocale(document.documentElement.lang)).then(setM, () => undefined); }, []);
  return (
    <main className={styles.page}>
      <section className={styles.card} role="alert" aria-busy={!m}>
        {m && (
          <>
            <h1 className={styles.h1}>{m.errorTitle}</h1>
            <p className={styles.muted}>{m.errorHint}</p>
            <button type="button" className={styles.btn} onClick={reset}>{m.retry}</button>
          </>
        )}
      </section>
    </main>
  );
}
