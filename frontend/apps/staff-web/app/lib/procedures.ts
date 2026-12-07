// CLN-048: pure rules for the procedure catalogue and the session form (React-free so they are unit-tested). The server repeats every
// check: settings against the item's field set (422 SETTINGS_INVALID), consent (409 CONSENT_REQUIRED), the fluence ceiling per
// Fitzpatrick type (422 FLUENCE_ABOVE_THRESHOLD) and the plan. No care wording lives here: it is whatever the clinic typed.
import type { SpecialtyProcedure, SpecialtySessionField, SpecialtySessionRequest } from "@nabd/api-client/generated";

export type { SpecialtyProcedure, SpecialtySessionField };
export const KINDS = ["peel", "laser", "other"] as const;
export type Kind = (typeof KINDS)[number];
export const REACTION_GRADES = [0, 1, 2, 3, 4] as const;
export const NEXT_DUE_MAX_DAYS = 730;

export type SessionDraft = { procedureId: string; values: Record<string, string>; grade: string; nextDue: string; reason: string };
export const EMPTY_SESSION: SessionDraft = { procedureId: "", values: {}, grade: "", nextDue: "", reason: "" };

export const kindOf = (p: SpecialtyProcedure): Kind => (KINDS as readonly string[]).includes(p.kind) ? p.kind : "other";

/** The first problem with the form, as a message key under shell.procedures, or null when it can be sent. */
export function sessionProblem(d: SessionDraft, fields: SpecialtySessionField[], visitId: string | null): string | null {
  if (!visitId) return "needVisit";
  if (!d.procedureId) return "pickProcedure";
  for (const f of fields) {
    const v = (d.values[f.key] ?? "").trim();
    if (v === "") { if (f.required) return "fieldRequired"; continue; }
    if (f.type === "string") continue;
    const n = Number(v);
    if (!Number.isFinite(n) || (f.type === "integer" && !Number.isInteger(n))) return "fieldNumber";
  }
  if (d.grade === "" || !(REACTION_GRADES as readonly number[]).includes(Number(d.grade))) return "gradeRequired";
  if (d.nextDue !== "" && !(Number.isInteger(Number(d.nextDue)) && Number(d.nextDue) >= 1 && Number(d.nextDue) <= NEXT_DUE_MAX_DAYS)) return "nextDueRange";
  return null;
}

/** The request body: only filled settings, numbers as numbers, the reason only when the server asked for it. */
export function sessionBody(d: SessionDraft, fields: SpecialtySessionField[], visitId: string, needReason: boolean): SpecialtySessionRequest {
  const settings: Record<string, unknown> = {};
  for (const f of fields) {
    const v = (d.values[f.key] ?? "").trim();
    if (v === "") continue;
    settings[f.key] = f.type === "string" ? v : Number(v);
  }
  return {
    queueEntryId: visitId, procedureId: d.procedureId, settings: settings as SpecialtySessionRequest["settings"], reactionGrade: Number(d.grade),
    ...(d.nextDue !== "" ? { nextDueInDays: Number(d.nextDue) } : {}),
    ...(needReason && d.reason.trim() !== "" ? { warningReason: d.reason.trim() } : {}),
  };
}

/** A 422 that asks for a reason before a fluence above the clinic's ceiling is saved. */
export const asksForReason = (problem: { code?: unknown } | null | undefined): boolean => problem?.code === "FLUENCE_ABOVE_THRESHOLD";

export type ItemDraft = { name: string; chargeCode: string; kind: Kind; preCare: string; postCare: string };
export const EMPTY_ITEM: ItemDraft = { name: "", chargeCode: "", kind: "peel", preCare: "", postCare: "" };
export const itemDraft = (p: SpecialtyProcedure): ItemDraft => ({ name: p.name, chargeCode: p.chargeCode, kind: kindOf(p), preCare: p.preCare ?? "", postCare: p.postCare ?? "" });
export const itemProblem = (d: ItemDraft): string | null => (d.name.trim() === "" ? "nameRequired" : d.chargeCode.trim() === "" ? "chargeRequired" : null);
