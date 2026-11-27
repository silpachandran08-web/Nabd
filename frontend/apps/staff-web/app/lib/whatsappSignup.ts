// COM-017: connect the clinic's own WhatsApp number through Meta's embedded signup. Contract: GET /v1/integrations/whatsapp ->
// { entitled, upgradePlan, signupAvailable, metaAppId, metaConfigId, sharedFallback, senders[] }; POST /v1/integrations/whatsapp/embedded-signup
// (X-Step-Up-Token, target "whatsapp-signup", Idempotency-Key) { code, phoneNumberId, wabaId } -> 202 { senderAccountId, status: "verifying" }.
// Meta's one-time code goes from the popup to this POST and nowhere else: it is never stored, logged or shown.

export const SIGNUP_TARGET = "whatsapp-signup";
export const META_SDK_URL = "https://connect.facebook.net/en_US/sdk.js";
export const META_GRAPH_VERSION = "v21.0";

export type WhatsAppSender = {
  id: string; kind: string; displayPhone: string | null; displayName: string | null; status: string;
  qualityRating: string | null; tier: string | null; templatesSubmitted: number | null; templatesTotal: number | null;
};
export type WhatsAppOverview = {
  entitled: boolean; upgradePlan: string | null; signupAvailable: boolean; metaAppId: string | null; metaConfigId: string | null;
  sharedFallback: boolean; senders: WhatsAppSender[];
};

/** What the popup reported: the numbers the owner picked, or that they closed it. */
export type SignupMessage = { phoneNumberId: string; wabaId: string } | { cancelled: true } | null;

/** A message from Meta's popup (origin facebook.com only). Anything else, or a payload without both ids, is ignored. */
export function parseSignupMessage(origin: string, data: unknown): SignupMessage {
  if (!/^https:\/\/([a-z0-9-]+\.)*facebook\.com$/.test(origin)) return null;
  let m: unknown = data;
  if (typeof data === "string") { try { m = JSON.parse(data); } catch { return null; } }
  if (!m || typeof m !== "object") return null;
  const r = m as { type?: unknown; event?: unknown; data?: { phone_number_id?: unknown; waba_id?: unknown } };
  if (r.type !== "WA_EMBEDDED_SIGNUP") return null;
  if (r.event === "CANCEL") return { cancelled: true };
  if (r.event !== "FINISH" && r.event !== "FINISH_ONLY_WABA") return null;
  const phone = String(r.data?.phone_number_id ?? "");
  const waba = String(r.data?.waba_id ?? "");
  return /^[0-9]{5,24}$/.test(phone) && /^[0-9]{5,24}$/.test(waba) ? { phoneNumberId: phone, wabaId: waba } : null;
}

/** The connect button: disabled (never hidden) while the plan lacks the entitlement, and while Meta's app ids are not configured. */
export function connectState(o: WhatsAppOverview | null): "loading" | "upgrade" | "unavailable" | "connected" | "ready" {
  if (!o) return "loading";
  if (!o.entitled) return "upgrade";
  if (o.senders.some((s) => s.kind === "TENANT" && s.status !== "disabled")) return "connected";
  return o.signupAvailable ? "ready" : "unavailable";
}

/** The clinic's own sender (the gateway allows one live own number). */
export const ownSender = (o: WhatsAppOverview | null) => o?.senders.find((s) => s.kind === "TENANT" && s.status !== "disabled") ?? null;

export const STEPS = ["connected", "verifying", "active"] as const;
/** Position of a sender status in the stepper; -1 for a state outside it (restricted, failed). */
export const stepIndex = (status: string) => (status === "active" ? 2 : status === "verifying" || status === "pending" ? 1 : -1);

/** Still moving towards 'active': the card polls while this holds. */
export const isSettling = (s: WhatsAppSender | null) => s !== null && (s.status === "verifying" || s.status === "pending");

export const canConnect = (code: string) => code.length === 6;

const problem = (e: unknown) => (e && typeof e === "object" && "status" in e ? (e as { status: number; code?: string; title?: string; problem?: { type?: unknown } }) : null);

/** Plain-words error key (under common.whatsappConnect.errors) for a failed POST. */
export function signupErrorKey(e: unknown): "network" | "notEntitled" | "exists" | "codeInvalid" | "unavailable" | "stepUp" | "notOwner" | "generic" {
  const p = problem(e);
  if (!p) return "network";
  const t = `${String(p.problem?.type ?? "")} ${p.code ?? ""} ${p.title ?? ""}`.toLowerCase();
  if (t.includes("not-entitled") || t.includes("not_entitled")) return "notEntitled";
  if (t.includes("sender-exists") || t.includes("sender_exists") || p.status === 409) return "exists";
  if (t.includes("meta-code-invalid") || t.includes("meta_code_invalid") || p.status === 422) return "codeInvalid";
  if (t.includes("step-up") || p.status === 401) return "stepUp";
  if (p.status === 403) return "notOwner";
  if (p.status === 503) return "unavailable";
  return "generic";
}
