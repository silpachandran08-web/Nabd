// CLN-044: pure model of the schema-driven specialty form (React-free, unit-tested). A field set arrives from
// GET /v1/specialty/field-sets/{code} as { jsonSchema, uiHints }; this turns it into field descriptors, checks a draft the way the
// server will (the server repeats every check and stays the authority: 422 SCHEMA_VALIDATION) and reads the server's schema paths.

export type Localized = Record<string, string>;
export type Widget = "text" | "textarea" | "chips" | "picker" | "stepper" | "date";
type Schema = { type?: string; enum?: unknown[]; format?: string; minimum?: number; maximum?: number; maxLength?: number; required?: string[]; properties?: Record<string, Schema> };
type Hint = { label?: Localized; widget?: Widget; options?: Record<string, Localized>; step?: number };
export type FieldSet = { id: string; scope: "visit" | "patient"; version: number; jsonSchema: Schema; uiHints: { fields?: Record<string, Hint> } };
export type Field = {
  key: string; label: string; widget: Widget; type: "string" | "integer" | "number"; required: boolean;
  options: { value: string; label: string }[]; min?: number; max?: number; step: number; maxLength?: number;
};
export type FieldError = "required" | "invalid" | "tooLong" | "tooSmall" | "tooBig";
export type Draft = Record<string, string>;

const WIDGETS: readonly Widget[] = ["text", "textarea", "chips", "picker", "stepper", "date"];
/** Chips for a short pick-list, a picker above this many options. */
export const MAX_CHIPS = 6;
const local = (l: Localized | undefined, locale: string, fallback: string) => l?.[locale] || l?.en || fallback;

/** Widget: the hint if it is a known one, else from the schema (enum -> chips/picker, date, number -> stepper, text). */
function widgetFor(s: Schema, hint: Hint | undefined): Widget {
  if (hint?.widget && WIDGETS.includes(hint.widget)) return hint.widget;
  if (Array.isArray(s.enum)) return s.enum.length > MAX_CHIPS ? "picker" : "chips";
  if (s.format === "date") return "date";
  if (s.type === "integer" || s.type === "number") return "stepper";
  return "text";
}

export function describe(set: Pick<FieldSet, "jsonSchema" | "uiHints">, locale: string): Field[] {
  const props = set.jsonSchema?.properties ?? {};
  const required = set.jsonSchema?.required ?? [];
  return Object.keys(props).map((key) => {
    const s = props[key] ?? {};
    const hint = set.uiHints?.fields?.[key];
    const type = s.type === "integer" || s.type === "number" ? s.type : "string";
    return {
      key, label: local(hint?.label, locale, key), widget: widgetFor(s, hint), type, required: required.includes(key),
      options: (Array.isArray(s.enum) ? s.enum : []).map(String).map((value) => ({ value, label: local(hint?.options?.[value], locale, value) })),
      min: s.minimum, max: s.maximum, step: hint?.step ?? (type === "integer" ? 1 : 0.1), maxLength: s.maxLength,
    };
  });
}

/** Stored values -> editable strings. */
export const toDraft = (fields: Field[], values: Record<string, unknown> | undefined): Draft =>
  Object.fromEntries(fields.map((f) => [f.key, values?.[f.key] == null ? "" : String(values[f.key])]));

const isDate = (v: string) => /^\d{4}-\d{2}-\d{2}$/.test(v) && !Number.isNaN(Date.parse(v)) && new Date(v).toISOString().slice(0, 10) === v;

/** One field's problem, or null. A blank optional field is fine (it is left out of the payload). */
export function fieldError(f: Field, raw: string): FieldError | null {
  const v = raw.trim();
  if (v === "") return f.required ? "required" : null;
  if (f.type !== "string") {
    const n = Number(v);
    if (!Number.isFinite(n) || (f.type === "integer" && !Number.isInteger(n))) return "invalid";
    if (f.min != null && n < f.min) return "tooSmall";
    if (f.max != null && n > f.max) return "tooBig";
    return null;
  }
  if (f.options.length > 0) return f.options.some((o) => o.value === v) ? null : "invalid";
  if (f.widget === "date" && !isDate(v)) return "invalid";
  if (f.maxLength != null && v.length > f.maxLength) return "tooLong";
  return null;
}

export function validate(fields: Field[], draft: Draft): Partial<Record<string, FieldError>> {
  const out: Partial<Record<string, FieldError>> = {};
  for (const f of fields) {
    const e = fieldError(f, draft[f.key] ?? "");
    if (e) out[f.key] = e;
  }
  return out;
}

/** The request's `values`: blanks left out, numbers as numbers. */
export function toValues(fields: Field[], draft: Draft): Record<string, string | number> {
  const out: Record<string, string | number> = {};
  for (const f of fields) {
    const v = (draft[f.key] ?? "").trim();
    if (v !== "") out[f.key] = f.type === "string" ? v : Number(v);
  }
  return out;
}

export const sameDraft = (a: Draft, b: Draft): boolean => Object.keys({ ...a, ...b }).every((k) => (a[k] ?? "") === (b[k] ?? ""));

/** Stepper +/-; an empty field starts at min (or 0), and the result stays inside min and max. */
export function step(f: Field, raw: string, dir: 1 | -1): string {
  const blank = raw.trim() === "" || !Number.isFinite(Number(raw));
  let next = blank ? (f.min ?? 0) : Number(raw) + dir * f.step;
  if (f.min != null) next = Math.max(f.min, next);
  if (f.max != null) next = Math.min(f.max, next);
  return String(Math.round(next * 1e6) / 1e6);
}

/** 422 SCHEMA_VALIDATION body -> field key -> server message. Paths are "/values/<key>" (visit) or "/value" (patient attribute). */
export function serverErrors(body: unknown, attributeKey?: string): Record<string, string> {
  const list = (body as { errors?: { path?: string; message?: string }[] } | null)?.errors;
  const out: Record<string, string> = {};
  for (const e of Array.isArray(list) ? list : []) {
    const m = /^\/values\/([^/]+)/.exec(e.path ?? "");
    const key = m ? m[1] : e.path === "/value" ? attributeKey : undefined;
    if (key && !(key in out)) out[key] = e.message ?? "";
  }
  return out;
}

/** What the form shows for one field set: "edit", "readonly" (view only) or "hidden" (nothing to show). */
export type Mode = "edit" | "readonly" | "hidden";
export function formMode(o: { canView: boolean; canEdit: boolean; planWritable: boolean; signed: boolean; canAmend: boolean; hasFields: boolean }): Mode {
  if (!o.hasFields || !o.canView) return "hidden";
  if (!o.canEdit || !o.planWritable) return "readonly";
  if (o.signed && !o.canAmend) return "readonly";
  return "edit";
}
