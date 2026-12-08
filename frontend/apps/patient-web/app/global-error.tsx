"use client";

import { useEffect, useState } from "react";
import { patientDir } from "./lib/patientLocales";
import { errorLocale, loadErrorCopy, type ErrorCopy } from "./lib/errorCopy";

// P-08: the root layout itself failed, so there are no fonts, tokens or lang attribute: self-contained markup, browser languages.
export default function GlobalError({ reset }: { error: Error & { digest?: string }; reset: () => void }) {
  const [locale] = useState(() => errorLocale(null, typeof navigator === "undefined" ? [] : navigator.languages));
  const [m, setM] = useState<ErrorCopy | null>(null);
  useEffect(() => { void loadErrorCopy(locale).then(setM, () => undefined); }, [locale]);
  return (
    <html lang={locale} dir={patientDir(locale)}>
      <body style={{ fontFamily: "system-ui, sans-serif", padding: 24 }}>
        <main role="alert" aria-busy={!m}>
          {m && (
            <>
              <h1>{m.errorTitle}</h1>
              <p>{m.errorHint}</p>
              <button type="button" onClick={reset} style={{ minBlockSize: 44, paddingInline: 16 }}>{m.retry}</button>
            </>
          )}
        </main>
      </body>
    </html>
  );
}
