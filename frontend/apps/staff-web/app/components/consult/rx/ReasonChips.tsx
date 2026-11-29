"use client";

import { useTranslations } from "next-intl";
import type { RxWarning } from "../shared";
import s from "../consultParts.module.css";

/** CLN-033: the one-tap reasons of an open warning, inline. The server's own list (warning.reasonOptions) and its own
 * wording; a tap records the decision at once (no separate dialog), the numbered keys do the same in the modal. */
export default function ReasonChips({ warning, busy, onPick }: { warning: RxWarning; busy: boolean; onPick: (code: string) => void }) {
  const t = useTranslations("consult.rxAlertTier");
  if (warning.reasonOptions.length === 0) return null;
  return (
    <span className={s.row} role="group" aria-label={t("quickReason")}>
      {warning.reasonOptions.map((o) => (
        <button key={o.code} type="button" className={`${s.btn} ${s.reasonBtn}`} disabled={busy} onClick={() => onPick(o.code)}>{o.label}</button>
      ))}
    </span>
  );
}
