"use client";

// CLN-044: structured specialty fields under the note. The field sets of the doctor's profile come from
// GET /v1/specialty/field-sets/{code}; the form is built from jsonSchema + uiHints (chips, steppers, pickers, dates), never from
// per-specialty code. Visit fields are saved per visit; patient fields are attributes that show on every later visit.
// Without <module>:edit (or after the plan lapsed) the values are shown read-only and there is no Save; on a signed note the
// form needs the amendment reason (the server answers 409 NOTE_SIGNED without it).
import { useLocale, useTranslations } from "next-intl";
import { useCallback, useEffect, useState } from "react";
import { getPermissions } from "../../../lib/session";
import { describe, formMode, sameDraft, serverErrors, step, toDraft, toValues, validate, type Draft, type Field, type FieldError, type FieldSet } from "../../../lib/specialtyFields";
import { useSpecialtyMe } from "../../../(clinic)/specialty/useSpecialtyMe";
import { EmptyState, ErrorState, Skeleton } from "../../ui/StateViews";
import { api, ApiError } from "../../../lib/api";
import p from "../consultParts.module.css";
import s from "./specialtyFields.module.css";

type Observation = { fieldSetId: string; schemaVersion: number; values: Record<string, unknown> };
type Attribute = { key: string; value: unknown };
type Loaded = { sets: FieldSet[]; observations: Observation[]; attributes: Attribute[] };
type Props = { entryId: string; patientId: string | null; locked: boolean };

export default function SpecialtyFieldForm({ entryId, patientId, locked }: Props) {
  const t = useTranslations("consult.specialtyFields");
  const me = useSpecialtyMe();
  const code = me.data?.primary ?? null;
  const [state, setState] = useState<"loading" | "ok" | "error">("loading");
  const [data, setData] = useState<Loaded | null>(null);
  const [tick, setTick] = useState(0);
  const reload = useCallback(() => setTick((n) => n + 1), []);

  useEffect(() => {
    if (!code || !patientId) return;
    let live = true;
    (async () => {
      try {
        const [fs, ob, at] = await Promise.all([
          api.get<{ sets: FieldSet[] }>(`/specialty/field-sets/${encodeURIComponent(code)}`),
          api.get<{ items: Observation[] }>(`/specialty/visits/${entryId}/observations`),
          api.get<{ items: Attribute[] }>(`/specialty/patients/${patientId}/attributes`),
        ]);
        if (live) { setData({ sets: fs.sets, observations: ob.items, attributes: at.items }); setState("ok"); }
      } catch {
        if (live) setState("error");
      }
    })();
    return () => { live = false; };
  }, [code, entryId, patientId, tick]);

  if (!code || !patientId || me.isPending) return null; // no profile: no section
  if (state === "loading") return <section className={p.card}><Skeleton rows={3} label={t("loading")} /></section>;
  if (state === "error" || !data) return <section className={p.card}><ErrorState message={t("loadFailed")} onRetry={() => { setState("loading"); reload(); }} retryLabel={t("retry")} /></section>;
  if (data.sets.length === 0) return null; // this profile defines no structured fields

  const mod = me.data?.config?.module;
  const perms = getPermissions();
  const canView = !!mod && perms.includes(`${mod}:view`);
  const canEdit = !!mod && perms.includes(`${mod}:edit`);
  const planWritable = me.data?.writable === true;
  return (
    <section className={p.card} aria-label={t("title")} data-specialty-fields={data.sets.length}>
      <h3 className={p.cardTitle}>{t("title")}</h3>
      {!planWritable && <div className={s.banner}>{t("planLapsed")}</div>}
      {data.sets.map((set) => {
        const mode = formMode({ canView, canEdit, planWritable, signed: set.scope === "visit" && locked, canAmend: canEdit, hasFields: Object.keys(set.jsonSchema?.properties ?? {}).length > 0 });
        return mode === "hidden" ? null : (
          <SetForm key={`${set.id}:${set.version}`} set={set} edit={mode === "edit"} signed={set.scope === "visit" && locked}
            saved={set.scope === "visit" ? data.observations.find((o) => o.fieldSetId === set.id)?.values : Object.fromEntries(data.attributes.map((a) => [a.key, a.value]))}
            entryId={entryId} patientId={patientId} onSaved={reload} />
        );
      })}
    </section>
  );
}

function SetForm({ set, edit, signed, saved, entryId, patientId, onSaved }: {
  set: FieldSet; edit: boolean; signed: boolean; saved: Record<string, unknown> | undefined; entryId: string; patientId: string;
  onSaved: () => void;
}) {
  const t = useTranslations("consult.specialtyFields");
  const locale = useLocale();
  const fields = describe(set, locale);
  const base = toDraft(fields, saved);
  const [draft, setDraft] = useState<Draft>(base);
  const [reason, setReason] = useState("");
  const [local, setLocal] = useState<Partial<Record<string, string>>>({});
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ kind: "ok" | "error"; text: string } | null>(null);
  const dirty = !sameDraft(draft, base);
  const errors = validate(fields, draft);
  const needsReason = signed && reason.trim().length < 5;

  async function save() {
    setMessage(null);
    const bad = validate(fields, draft);
    if (Object.keys(bad).length > 0 || needsReason) { setLocal(Object.fromEntries(Object.entries(bad).map(([k, e]) => [k, t(`errors.${e as FieldError}`)]))); return; }
    setLocal({});
    setBusy(true);
    try {
      const values = toValues(fields, draft);
      const calls = set.scope === "visit"
        ? [{ key: "", res: () => api.put(`/specialty/visits/${entryId}/observations/${set.id}`, { version: set.version, values, ...(signed ? { amendmentReason: reason.trim() } : {}) }) }]
        : fields.filter((f) => (draft[f.key] ?? "") !== (base[f.key] ?? "") && f.key in values).map((f) => ({ key: f.key,
          res: () => api.put(`/specialty/patients/${patientId}/attributes/${encodeURIComponent(f.key)}`, { version: set.version, value: values[f.key] }) }));
      for (const c of calls) {
        try {
          await c.res();
        } catch (e) {
          if (!(e instanceof ApiError)) throw e;
          const fieldErrs = serverErrors(e.problem, c.key);
          if (e.status === 422 && Object.keys(fieldErrs).length > 0) setLocal(fieldErrs);
          setMessage({ kind: "error", text: e.code === "NOTE_SIGNED" ? t("noteSigned") : e.code === "SCHEMA_VERSION_STALE" ? t("stale") : e.code === "ENTITLEMENT_EXPIRED" ? t("planLapsed") : t("saveFailed") });
          if (e.code === "SCHEMA_VERSION_STALE") onSaved();
          return;
        }
      }
      setMessage({ kind: "ok", text: t("saved") });
      onSaved();
    } catch {
      setMessage({ kind: "error", text: t("offline") });
    } finally {
      setBusy(false);
    }
  }

  if (!edit) {
    const shown = fields.filter((f) => (base[f.key] ?? "") !== "");
    return shown.length === 0 ? <EmptyState title={t("empty")} icon="inbox" /> : (
      <dl className={s.group} data-field-set={set.id} data-readonly="true">
        {shown.map((f) => <div key={f.key} className={s.readRow}><dt>{f.label}</dt><dd>{f.options.find((o) => o.value === base[f.key])?.label ?? base[f.key]}</dd></div>)}
      </dl>
    );
  }
  return (
    <form className={s.group} data-field-set={set.id} onSubmit={(e) => { e.preventDefault(); void save(); }} noValidate>
      {fields.map((f) => (
        <FieldInput key={f.key} f={f} value={draft[f.key] ?? ""} error={local[f.key]} disabled={busy}
          onChange={(v) => { setDraft((d) => ({ ...d, [f.key]: v })); setLocal((l) => ({ ...l, [f.key]: undefined })); setMessage(null); }} />
      ))}
      {signed && (
        <div className={s.field}>
          <label className={s.label} htmlFor={`${set.id}-reason`}>{t("amendReason")}</label>
          <input id={`${set.id}-reason`} className={s.input} value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} />
          <span className={p.muted}>{t("amendReasonHint")}</span>
        </div>
      )}
      <div className={s.actions}>
        <button type="submit" className={s.save} disabled={busy || !dirty || Object.keys(errors).length > 0 || needsReason}>{busy ? t("saving") : t("save")}</button>
        {message && <span className={message.kind === "ok" ? s.ok : s.error} role={message.kind === "ok" ? "status" : "alert"}>{message.text}</span>}
      </div>
    </form>
  );
}

function FieldInput({ f, value, error, disabled, onChange }: { f: Field; value: string; error?: string; disabled: boolean; onChange: (v: string) => void }) {
  const t = useTranslations("consult.specialtyFields");
  const id = `sf-${f.key}`;
  const invalid = error ? true : undefined;
  let control;
  if (f.widget === "chips") {
    control = (
      <div className={s.chips} role="radiogroup" aria-labelledby={`${id}-l`}>
        {f.options.map((o) => (
          <button key={o.value} type="button" role="radio" aria-checked={value === o.value} disabled={disabled}
            className={`${s.chip} ${value === o.value ? s.chipOn : ""}`} onClick={() => onChange(value === o.value ? "" : o.value)}>{o.label}</button>
        ))}
      </div>
    );
  } else if (f.widget === "picker") {
    control = (
      <select id={id} className={s.select} value={value} disabled={disabled} aria-invalid={invalid} onChange={(e) => onChange(e.target.value)}>
        <option value="">{t("choose")}</option>
        {f.options.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
      </select>
    );
  } else if (f.widget === "stepper") {
    control = (
      <div className={s.stepper}>
        <button type="button" className={s.stepBtn} aria-label={t("decrease")} disabled={disabled} onClick={() => onChange(step(f, value, -1))}>−</button>
        <input id={id} className={`${s.input} ${s.stepInput}`} inputMode="decimal" value={value} disabled={disabled} aria-invalid={invalid} onChange={(e) => onChange(e.target.value)} />
        <button type="button" className={s.stepBtn} aria-label={t("increase")} disabled={disabled} onClick={() => onChange(step(f, value, 1))}>+</button>
      </div>
    );
  } else if (f.widget === "textarea") {
    control = <textarea id={id} className={s.textarea} value={value} maxLength={f.maxLength} disabled={disabled} aria-invalid={invalid} onChange={(e) => onChange(e.target.value)} />;
  } else {
    control = <input id={id} className={s.input} type={f.widget === "date" ? "date" : "text"} value={value} maxLength={f.maxLength} disabled={disabled} aria-invalid={invalid} onChange={(e) => onChange(e.target.value)} />;
  }
  return (
    <div className={s.field} data-field={f.key}>
      <label id={`${id}-l`} className={s.label} htmlFor={f.widget === "chips" ? undefined : id}>{f.label}{f.required ? " *" : ""}</label>
      {control}
      {error && <span className={s.error} role="alert">{error}</span>}
    </div>
  );
}
