// COM-053: the recall-rules editor's rules: the draft the owner types and the request built from it. Pure, no I/O.
export type TriggerType = "charge" | "chronic_condition" | "vaccine";
export const TRIGGER_TYPES: readonly TriggerType[] = ["charge", "chronic_condition", "vaccine"];

export type RecallRule = {
  id: string; name: string; specialty: string | null;
  trigger: { type: TriggerType; chargeCode?: string | null; condition?: string | null; vaccine?: string | null };
  intervalDays: number | null; callbackAfterDays: number; maxMessages: number; purpose: string; active: boolean;
};
export type Draft = { name: string; type: TriggerType; ref: string; intervalDays: string; callbackAfterDays: string; maxMessages: string };
export type DraftProblem = "name" | "ref" | "interval" | "callback" | "max";

export const EMPTY_DRAFT: Draft = { name: "", type: "charge", ref: "", intervalDays: "", callbackAfterDays: "7", maxMessages: "2" };

export const refOf = (r: RecallRule): string => r.trigger.chargeCode ?? r.trigger.condition ?? r.trigger.vaccine ?? "";
export const toDraft = (r: RecallRule): Draft => ({ name: r.name, type: r.trigger.type, ref: refOf(r), intervalDays: r.intervalDays == null ? "" : String(r.intervalDays),
  callbackAfterDays: String(r.callbackAfterDays), maxMessages: String(r.maxMessages) });

const whole = (s: string, lo: number, hi: number) => /^\d+$/.test(s.trim()) && +s >= lo && +s <= hi;

/** The first rule the draft breaks (same limits as the server), or null. A charge rule needs a code and an interval; the others take their date from the register / calendar. */
export function draftProblem(d: Draft): DraftProblem | null {
  if (d.name.trim().length < 1 || d.name.trim().length > 80) return "name";
  if (d.ref.trim().length > 64 || (d.type === "charge" && d.ref.trim() === "")) return "ref";
  if (d.type === "charge" ? !whole(d.intervalDays, 1, 730) : d.intervalDays.trim() !== "" && !whole(d.intervalDays, 1, 730)) return "interval";
  if (!whole(d.callbackAfterDays, 1, 90)) return "callback";
  if (!whole(d.maxMessages, 1, 10)) return "max";
  return null;
}

export function toRequest(d: Draft) {
  const ref = d.ref.trim();
  const trigger = d.type === "charge" ? { type: d.type, chargeCode: ref } : d.type === "chronic_condition" ? { type: d.type, condition: ref } : { type: d.type, vaccine: ref };
  return { name: d.name.trim(), trigger, ...(d.intervalDays.trim() === "" ? {} : { intervalDays: +d.intervalDays }), callbackAfterDays: +d.callbackAfterDays, maxMessages: +d.maxMessages };
}
