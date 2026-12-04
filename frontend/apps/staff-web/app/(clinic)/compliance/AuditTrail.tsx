"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./compliance.module.css";
import Dialog from "../../components/ui/Dialog";
import StatusPill from "../../components/ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../../components/ui/StateViews";
import { can } from "../../lib/permissions";
import { api, ApiError } from "../../lib/api";
import { eventsQuery, exportBody, exportFileName, lastDays, periodBounds, tooLong, type Filters, type Kind, type Period, type Subject } from "./auditTrailRules";

// PLT-040 (prototype 'owner.compliance', audit tab). Matches GET /v1/audit/events, POST /v1/audit/exports and GET /v1/audit/exports/{id}.
type Item = {
  at: string; kind: "write" | "read"; actor: { id: string | null; name: string | null; role: string | null }; action: string; resourceType: string;
  resourceId: string | null; patientId: string | null; patientName: string | null; purpose: string | null; ip: string | null;
};
type Person = { id: string; name: string };

const when = (iso: string) => new Date(iso).toLocaleString();

export default function AuditTrail() {
  const t = useTranslations("common.auditTrail");
  const [subjectType, setSubjectType] = useState<Subject["type"]>("patient");
  const [subject, setSubject] = useState<Person | null>(null);
  const [kind, setKind] = useState<Kind>("all");
  const [action, setAction] = useState("");
  const [period, setPeriod] = useState<Period>(() => lastDays(30, new Date()));
  const [applied, setApplied] = useState<Filters | null>(null);
  const [items, setItems] = useState<Item[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState<Item | null>(null);
  const [exporting, setExporting] = useState(false);
  const [exportError, setExportError] = useState<string | null>(null);
  const seq = useRef(0); // a slow earlier answer never overwrites a later search

  const pickedSubject: Subject = subjectType === "all" || !subject ? { type: "all" } : { type: subjectType, id: subject.id };
  const problem = tooLong(period) ? t("rangeTooLarge") : !periodBounds(period) ? t("badPeriod") : subjectType !== "all" && !subject ? t("pickSomeone") : null;

  const load = useCallback(async (f: Filters, cursor?: string) => {
    const q = eventsQuery(f, cursor);
    if (!q) return;
    const mine = ++seq.current;
    setError(null);
    try {
      const page = await api.get<{ items: Item[]; nextCursor: string | null }>(`/audit/events?${q}`);
      if (mine !== seq.current) return;
      setItems((prev) => (cursor ? [...(prev ?? []), ...page.items] : page.items));
      setNext(page.nextCursor);
    } catch (e) {
      if (mine !== seq.current) return;
      setError(e instanceof ApiError && e.code === "RANGE_TOO_LARGE" ? t("rangeTooLarge") : t("loadError"));
    }
  }, [t]);

  // first view: the whole clinic, last 30 days, so the screen is never empty-handed
  useEffect(() => {
    const f: Filters = { subject: { type: "all" }, kind: "all", action: "", period: lastDays(30, new Date()) };
    void Promise.resolve().then(() => { setApplied(f); return load(f); });
  }, [load]);

  function search() {
    if (problem) return;
    const f: Filters = { subject: pickedSubject, kind, action, period };
    setApplied(f);
    setItems(null);
    setNext(null);
    void load(f);
  }

  async function exportCsv() {
    const f = applied;
    const body = f && exportBody(f);
    if (!f || !body) return;
    setExporting(true);
    setExportError(null);
    try {
      const acc = await api.post<{ exportId: string }>("/audit/exports", body);
      const done = await api.get<{ csv: string }>(`/audit/exports/${acc.exportId}`);
      const url = URL.createObjectURL(new Blob([done.csv], { type: "text/csv;charset=utf-8" }));
      const a = document.createElement("a");
      a.href = url;
      a.download = exportFileName(f.period);
      a.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      setExportError(e instanceof ApiError && e.status === 413 ? t("tooManyRows") : e instanceof ApiError && e.status === 429 ? t("exportLimit") : t("exportError"));
    } finally {
      setExporting(false);
    }
  }

  return (
    <section className={styles.card} aria-labelledby="at-h">
      <h2 id="at-h" className={styles.h2}>{t("title")}</h2>
      <p className={styles.muted}>{t("intro")}</p>
      <div className={styles.actions} role="group" aria-label={t("who")}>
        {(["patient", "staff", "all"] as const).map((s) => (
          (s !== "staff" || can("staff:view")) && (
            <button key={s} type="button" className={subjectType === s ? styles.primary : styles.secondary} aria-pressed={subjectType === s}
              onClick={() => { setSubjectType(s); setSubject(null); }}>
              {t(`subject.${s}`)}
            </button>
          )
        ))}
      </div>
      {subjectType === "patient" && <PatientPicker value={subject} onChange={setSubject} />}
      {subjectType === "staff" && <StaffPicker value={subject} onChange={setSubject} />}
      <div className={styles.actions}>
        <label className={styles.field}>{t("kind")}
          <select className={styles.input} value={kind} onChange={(e) => setKind(e.target.value as Kind)}>
            <option value="all">{t("kindAll")}</option>
            <option value="write">{t("kindWrite")}</option>
            <option value="read">{t("kindRead")}</option>
          </select>
        </label>
        <label className={styles.field}>{t("action")}
          <input className={styles.input} value={action} maxLength={100} placeholder="patient.updated" onChange={(e) => setAction(e.target.value)} />
        </label>
        <label className={styles.field}>{t("from")}
          <input className={styles.input} type="date" value={period.from} max={period.to} onChange={(e) => setPeriod({ ...period, from: e.target.value })} />
        </label>
        <label className={styles.field}>{t("to")}
          <input className={styles.input} type="date" value={period.to} min={period.from} onChange={(e) => setPeriod({ ...period, to: e.target.value })} />
        </label>
      </div>
      <div className={styles.actions}>
        <button type="button" className={styles.secondary} onClick={() => setPeriod(lastDays(30, new Date()))}>{t("last30")}</button>
        <button type="button" className={styles.secondary} onClick={() => setPeriod(lastDays(365, new Date()))}>{t("last12")}</button>
        <button type="button" className={styles.primary} disabled={!!problem} onClick={search}>{t("search")}</button>
        {can("compliance:export") && (
          <button type="button" className={styles.secondary} disabled={exporting || !applied || !items?.length} onClick={exportCsv}>
            {exporting ? t("exporting") : t("export")}
          </button>
        )}
      </div>
      {problem && <div className={styles.muted} role="status">{problem}</div>}
      {exportError && <div className={styles.error} role="alert">{exportError}</div>}
      {items === null && !error ? <Skeleton rows={4} label={t("loading")} />
        : error ? <ErrorState message={error} onRetry={() => applied && load(applied)} />
        : items!.length === 0 ? <EmptyState icon="shield" title={t("empty")} hint={t("emptyHint")} />
        : (
          <>
            <ul className={styles.history} aria-label={t("title")}>
              {items!.map((i, n) => (
                <li key={`${i.kind}-${i.at}-${n}`} data-testid="audit-row">
                  <StatusPill tone={i.kind === "read" ? "info" : "warn"} label={i.kind === "read" ? t("viewed") : t("changed")} />{" "}
                  <strong>{i.actor.name ?? "?"}</strong>{i.actor.role ? ` (${i.actor.role})` : ""} · {i.action}
                  {i.patientName && <span> · {i.patientName}</span>}
                  <span className={styles.muted}> {when(i.at)}{i.purpose ? ` · ${i.purpose}` : ""}</span>{" "}
                  <button type="button" className={styles.secondary} onClick={() => setOpen(i)}>{t("details")}</button>
                </li>
              ))}
            </ul>
            {next && applied && <button type="button" className={styles.secondary} onClick={() => load(applied, next)}>{t("loadMore")}</button>}
          </>
        )}
      {open && (
        <Dialog title={t("detailTitle")} onClose={() => setOpen(null)}>
          <dl className={styles.dialogBody}>
            {([
              ["time", when(open.at)], ["who", `${open.actor.name ?? "?"}${open.actor.role ? ` (${open.actor.role})` : ""}`],
              ["what", open.kind === "read" ? t("viewed") : t("changed")], ["actionLabel", open.action], ["resource", open.resourceType],
              ["patient", open.patientName ?? open.patientId ?? "-"], ["purpose", open.purpose ?? "-"], ["ip", open.ip ?? "-"],
            ] as const).map(([k, v]) => (
              <div key={k}><dt className={styles.muted}>{t(`detail.${k}`)}</dt><dd>{v}</dd></div>
            ))}
          </dl>
        </Dialog>
      )}
    </section>
  );
}

function PatientPicker({ value, onChange }: { value: Person | null; onChange: (p: Person | null) => void }) {
  const t = useTranslations("common.auditTrail");
  const [q, setQ] = useState("");
  const [hits, setHits] = useState<Person[]>([]);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const term = q.trim();
    let cancelled = false;
    const timer = setTimeout(async () => {
      if (term.length < 2) { if (!cancelled) { setHits([]); setFailed(false); } return; }
      try {
        const page = await api.get<{ data?: Person[] }>(`/patients?q=${encodeURIComponent(term)}&limit=6`);
        if (!cancelled) { setHits((page.data ?? []).map((p) => ({ id: p.id, name: p.name }))); setFailed(false); }
      } catch { if (!cancelled) setFailed(true); }
    }, 250);
    return () => { cancelled = true; clearTimeout(timer); };
  }, [q]);
  if (value) {
    return <div className={styles.actions}><strong>{value.name}</strong><button type="button" className={styles.secondary} onClick={() => { onChange(null); setQ(""); }}>{t("change")}</button></div>;
  }
  return (
    <div className={styles.field}>
      <label>{t("findPatient")}<input className={styles.input} value={q} onChange={(e) => setQ(e.target.value)} /></label>
      {failed && <div className={styles.muted} role="status">{t("searchFailed")}</div>}
      {hits.length > 0 && (
        <ul className={styles.history} aria-label={t("findPatient")}>
          {hits.map((p) => <li key={p.id}><button type="button" className={styles.secondary} onClick={() => onChange(p)}>{p.name}</button></li>)}
        </ul>
      )}
    </div>
  );
}

function StaffPicker({ value, onChange }: { value: Person | null; onChange: (p: Person | null) => void }) {
  const t = useTranslations("common.auditTrail");
  const [staff, setStaff] = useState<Person[] | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    void api.get<{ data: Person[] }>("/staff?limit=50").then((r) => setStaff(r.data.map((s) => ({ id: s.id, name: s.name })))).catch(() => { setStaff([]); setFailed(true); });
  }, []);
  if (staff === null) return <Skeleton rows={1} label={t("loading")} />;
  return (
    <label className={styles.field}>{t("pickStaff")}
      <select className={styles.input} value={value?.id ?? ""} onChange={(e) => onChange(staff.find((s) => s.id === e.target.value) ?? null)}>
        <option value="">{t("choose")}</option>
        {staff.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
      </select>
      {failed && <span className={styles.muted} role="status">{t("searchFailed")}</span>}
    </label>
  );
}
