"use client";

import Link from "next/link";
import { useState } from "react";
import { findApi, type SearchItem } from "../lib/findApi";
import { formatWhen, makeT } from "./util";
import type { FindMessages } from "../lib/findMessages";
import styles from "./linkflow.module.css";

type State = { kind: "idle" } | { kind: "loading" } | { kind: "error" } | { kind: "emergency"; numbers: string[] } | { kind: "done"; items: SearchItem[]; next: string | null };

/** ACC-050: search to a doctor. The symptom text stays in this component's state; the page address never changes. */
export default function FindSearch({ messages, locale }: { messages: FindMessages; locale: string }) {
  const t = makeT(messages);
  const [specialty, setSpecialty] = useState("");
  const [q, setQ] = useState("");
  const [state, setState] = useState<State>({ kind: "idle" });
  const api = findApi();

  async function run(cursor: string | null, prior: SearchItem[]) {
    setState({ kind: "loading" });
    try {
      const r = await api.search({ q: q.trim() || undefined, specialty: specialty.trim() || undefined, lang: locale.split("-")[0], cursor });
      if (r.emergency) setState({ kind: "emergency", numbers: r.emergency.numbers });
      else setState({ kind: "done", items: [...prior, ...r.items], next: r.nextCursor });
    } catch {
      setState({ kind: "error" });
    }
  }

  return (
    <section className={styles.card}>
      <h1 className={styles.h1}>{t("findTitle")}</h1>
      <p className={styles.muted}>{t("findHint")}</p>
      <form className={styles.actions} onSubmit={(e) => { e.preventDefault(); void run(null, []); }}>
        <div className={styles.field}>
          <label htmlFor="find-spec">{t("findSpecialty")}</label>
          <input id="find-spec" className={styles.textInput} value={specialty} maxLength={40} onChange={(e) => setSpecialty(e.target.value)} />
        </div>
        <div className={styles.field}>
          <label htmlFor="find-q">{t("findQuery")}</label>
          <input id="find-q" className={styles.textInput} value={q} maxLength={200} autoComplete="off" onChange={(e) => setQ(e.target.value)} />
        </div>
        <button type="submit" className={styles.btn} disabled={state.kind === "loading"}>{t("findGo")}</button>
      </form>
      <div aria-live="polite">
        {state.kind === "loading" ? <div className={styles.skel} role="status" aria-label={t("findLoading")} /> : null}
        {state.kind === "error" ? <p className={styles.alert} role="alert">{t("findError")}</p> : null}
        {state.kind === "emergency" ? (
          <div className={styles.warn} role="alert"><p>{t("findEmergency")}</p><ul className={styles.chips}>{state.numbers.map((n) => <li key={n} dir="ltr">{n}</li>)}</ul></div>
        ) : null}
        {state.kind === "done" && state.items.length === 0 ? <p className={styles.muted}>{t("findEmpty")}</p> : null}
        {state.kind === "done" && state.items.length > 0 ? (
          <>
            <ul className={styles.list}>
              {state.items.map((it) => (
                <li key={it.doctorId} className={styles.row}>
                  <strong>{it.doctorName}</strong>
                  <span className={styles.muted}>{[it.specialty, it.clinicName].filter(Boolean).join(" · ")}</span>
                  {it.nextSlot ? <span>{t("findNext")}: {formatWhen(it.nextSlot, locale, { time: true })}</span> : null}
                  {it.waitBand ? <span className={styles.muted}>{t("findWait", { band: it.waitBand })}</span> : null}
                  {it.clinicSlug
                    ? <Link className={styles.btn} href={`/clinic/${it.clinicSlug}/doctor/${it.doctorId}`}>{t("findBook")}</Link>
                    : <span className={styles.muted}>{t("findNoOnline")}</span>}
                </li>
              ))}
            </ul>
            {state.next ? <button type="button" className={styles.btnGhost} onClick={() => void run(state.next, state.items)}>{t("findMore")}</button> : null}
          </>
        ) : null}
      </div>
    </section>
  );
}
