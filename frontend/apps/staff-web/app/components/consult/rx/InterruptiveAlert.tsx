"use client";

import { useTranslations } from "next-intl";
import { useEffect } from "react";
import Dialog from "../../ui/Dialog";
import Icon from "../../ui/Icon";
import { WARNING_TITLE_ID } from "../RxWarnings";
import type { RxWarning } from "../shared";
import { reasonForKey, whyLines } from "./alertTier";
import s from "../consultParts.module.css";

/** CLN-033: the only alert that interrupts. Shows the pair, the mechanism, the source and the reasons; keys 1-N pick a
 * reason. Closing it (button, Escape) records nothing: the line stays unresolved and signing stays blocked. */
export default function InterruptiveAlert({ warning, itemName, busy, error, onPick, onDismiss }: {
  warning: RxWarning; itemName: string; busy: boolean; error: string | null; onPick: (code: string) => void; onDismiss: () => void;
}) {
  const t = useTranslations("consult.rxAlertTier");
  const ti = useTranslations("consult.rxInteractions");
  const g = useTranslations("glossary");
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (busy || e.metaKey || e.ctrlKey || e.altKey || target?.closest("textarea,input")) return;
      const r = reasonForKey(warning.reasonOptions, e.key);
      if (r) { e.preventDefault(); onPick(r.code); }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [warning, busy, onPick]);
  return (
    <Dialog title={t("title")} onClose={onDismiss}>
      <div className={s.stack} data-testid="rx-interruptive-alert">
        <div className={`${s.notice} ${s.noticeDanger}`} role="alert">
          <Icon name="alert" size={16} />
          <span>
            <strong>{g(WARNING_TITLE_ID[warning.kind])}</strong>{" "}
            <span data-testid="rx-alert-pair">{itemName}{warning.otherDrug ? ` + ${warning.otherDrug}` : ` · ${warning.matched}`}</span>
          </span>
        </div>
        <dl className={s.stack}>
          {whyLines(warning).map((l) => <div key={l.id}><dt className={s.muted}>{ti(l.id)}</dt><dd>{l.text}</dd></div>)}
        </dl>
        <p className={s.muted}>{t("pickReason", { n: warning.reasonOptions.length })}</p>
        <div className={s.stack}>
          {warning.reasonOptions.map((o, i) => (
            <button key={o.code} type="button" className={`${s.btn} ${s.reasonBtn}`} disabled={busy} onClick={() => onPick(o.code)}>
              {i < 9 ? `${i + 1}. ` : ""}{o.label}
            </button>
          ))}
        </div>
        {error && <div className={`${s.notice} ${s.noticeDanger}`} role="alert">{error}</div>}
      </div>
      <div className={s.dialogActions}>
        <button type="button" className={s.btn} onClick={onDismiss}>{t("decideLater")}</button>
      </div>
    </Dialog>
  );
}
