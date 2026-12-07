// FEF-061: the calls patient-web makes. Contract with patient-edge (patient-auth, aud=patient) and the IDC-015 secure-link service,
// written against the story spec; the services are not in this tree yet, so the shapes below are the agreed interface (see the FEF-061 report).
//
//   GET  {base}/patient-links/{linkId}                 -> LinkInfo           (no token; says nothing about the document type)
//   POST {base}/patient-links/{linkId}/otp             -> 202 {resendAfterSeconds}
//   POST {base}/patient-links/{linkId}/otp/verify      -> 200 {accessToken}  (patient session aud=patient, bound to this link)
//   GET  {base}/patient-links/{linkId}/content         -> Resolved           (Bearer)
//   GET  {base}/patient-links/{linkId}/document        -> file bytes         (Bearer)
//   POST {base}/exchange/consents/{id}/patient-decision -> 200 {status}      (Bearer, Idempotency-Key; 409 ARTEFACT_CHANGED, 410 EXPIRED)
//   GET  {base}/public/rx/verify/{token}                -> RxVerification     (CLN-023, public; 404 unknown, 429 rate limited)
//
// IDC-015 (in this tree, Core): a link Core minted is opened on Core's own two public calls; the code is checked by `open`, which
// answers with the content, so there is no session token.
//   POST {base}/public/links/{token}/otp                -> 202 (no body)      (410 link-expired, 423 link-locked, 429)
//   POST {base}/public/links/{token}/open {otp}         -> 200 {fileUrl, mime, title, packageCard, dataExport}   (401 otp-invalid, 410, 423)
//   GET  {base}/public/tele/{token}                     -> TeleSession        (CLN-059, public; 404 unknown, 410 LINK_EXPIRED, 429)
//   POST {base}/public/tele/{token}/device-check        -> 204                (CLN-059)
//   GET  {base}/public/rx/keys                          -> JWKS               (CLN-023, public)
//   GET  {base}/public/lab/verify/{code}                -> LabVerification    (PHL-049, public; 404 unknown)
//
// The access token lives in component state only: never in a URL, storage or cookie.

import type { LabVerification } from "./labVerify";
import type { Jwks, RxVerification } from "./rxVerify";
import type { TeleSession } from "./teleJoin";

export const API_BASE = (process.env.NEXT_PUBLIC_PATIENT_API_BASE_URL ?? "http://localhost:8080/v1").replace(/\/$/, "");
const TIMEOUT_MS = 15000;

export type LinkInfo = { clinicName: string };
export type ConsentSummary = {
  consentId: string; requester: string; categories: string[]; from: string; to: string;
  purpose: string; validUntil: string; artefactHash: string; decided?: "approve" | "decline" | null;
};
/** IDC-009: GET {base}/proxy-invites/{token} (public; the token is the credential, the OTP proves the phone). */
export type ProxyInvite = { clinicName: string; relation: string; caregiverFirstName: string; expiresAt: string };
export type ProxyScope = "BOOK_ONLY" | "BOOK_AND_RECORDS" | "FULL";
/** IDC-012: GET {base}/me/profile-claims/{token} (public; the OTP goes to the young adult's own number). */
export type ProfileClaim = { clinicName: string; firstName: string; guardianFirstName: string; opensOn: string; expiresAt: string; ownPhone: boolean };
export type KeepScope = "NONE" | "BOOK_ONLY" | "BOOK_AND_RECORDS";
/** ADM-015: GET {base}/public/exports/{token} (the owner's data export link; every download needs an OTP to the owner's mobile). */
export type ExportLink = { clinicName: string; expiresAt: string; downloadsLeft: number };
/** ADM-051: GET {base}/public/report-links/{token} (a scheduled report; every download needs a code sent to the recipient). */
export type ReportLink = ExportLink & { format: "pdf" | "xlsx" };
export type Booking = { doctorName: string; clinicName: string; address?: string | null; startsAt: string; timeZone: string; status: "confirmed" | "held" | "cancelled" };
/** COM-044: the package card behind its secure link (core: SecureLinkOpenResponse.packageCard). Amounts are in `currency`. */
export type PackageCard = {
  packageName: string; status: "active" | "grace" | "expired" | "completed" | "refunded" | "cancelled";
  items: { name: string; used: number; total: number }[]; sessionsUsed: number; sessionsTotal: number;
  validUntil?: string | null; graceUntil?: string | null; paid: number; due: number; saved: number; currency?: string | null;
};
/** PLT-047: the patient's data package (core: SecureLinkOpenResponse.dataExport), a zip handed over once the code is right. */
export type DataExportFile = { fileName: string; contentBase64: string; sha256: string };
export type Resolved =
  | { kind: "document"; contentType: string; fileName?: string | null }
  | { kind: "package"; card: PackageCard }
  | { kind: "dataExport"; file: DataExportFile }
  // shortcut: a Core file link is opened in a new tab, not previewed in the page (see the "file" kind); an inline preview needs security's decision on how patient-web loads the signed URL.
  | { kind: "unsupported" }
  // IDC-015: a Core file link (Rx, invoice, report, document). The 60-second signed URL is opened by navigation (a new tab), never fetched or framed here,
  // so this origin needs no CORS or frame-src grant for the file store.
  | { kind: "file"; url: string; mime: string }
  | { kind: "consent"; consent: ConsentSummary }
  | { kind: "booking"; booking: Booking };

/** Why a call failed, in the only terms the UI cares about. */
export type Failure = "expired" | "wrong_code" | "too_many" | "changed" | "not_open" | "own_phone" | "network";
export class PatientApiError extends Error {
  failure: Failure;
  status: number;
  constructor(failure: Failure, status = 0) { super(failure); this.failure = failure; this.status = status; }
}

type Fetch = typeof fetch;

/** Maps a non-2xx answer to a Failure. 404 counts as expired: an unknown link must look like an old one. */
export function failureOf(status: number, code: string | null): Failure {
  if (status === 410 || status === 404) return "expired";
  if (status === 409 && code === "ARTEFACT_CHANGED") return "changed";
  if (status === 409 && code === "claim-not-open") return "not_open";
  if (status === 422 && code === "own-phone-required") return "own_phone";
  if (status === 429 || (status === 423 && code === "Link locked")) return "too_many"; // IDC-015: five wrong codes lock the link for 30 minutes
  if (status === 401 || status === 403) return code === "EXPIRED" ? "expired" : "wrong_code";
  return "network";
}

async function codeOf(res: Response): Promise<string | null> {
  try {
    const body = (await res.clone().json()) as { code?: unknown; title?: unknown };
    return typeof body.code === "string" ? body.code : typeof body.title === "string" ? body.title : null;
  } catch { return null; }
}

async function call(f: Fetch, path: string, init: RequestInit & { token?: string; idempotencyKey?: string } = {}): Promise<Response> {
  const { token, idempotencyKey, ...rest } = init;
  const headers = new Headers(rest.headers);
  if (token) headers.set("Authorization", `Bearer ${token}`);
  if (idempotencyKey) headers.set("Idempotency-Key", idempotencyKey);
  if (rest.body) headers.set("Content-Type", "application/json");
  let res: Response;
  try {
    res = await f(`${API_BASE}${path}`, { ...rest, headers, cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer", signal: AbortSignal.timeout(TIMEOUT_MS) });
  } catch { throw new PatientApiError("network"); }
  if (!res.ok) throw new PatientApiError(failureOf(res.status, await codeOf(res)), res.status);
  return res;
}

const enc = encodeURIComponent;

/** IDC-015: a link Core minted. Its token is exactly 48 bytes in base64url (SecureLinkService.tenantOf refuses anything else). */
export const isCoreLink = (linkId: string) => /^[A-Za-z0-9_-]{64}$/.test(linkId);

export const patientApi = (f: Fetch = (...a) => fetch(...a)) => ({
  linkInfo: async (linkId: string): Promise<LinkInfo> => (await call(f, `/patient-links/${enc(linkId)}`)).json(),
  requestOtp: async (linkId: string): Promise<{ resendAfterSeconds: number }> => (await call(f, `/patient-links/${enc(linkId)}/otp`, { method: "POST" })).json(),
  verifyOtp: async (linkId: string, code: string): Promise<{ accessToken: string }> =>
    (await call(f, `/patient-links/${enc(linkId)}/otp/verify`, { method: "POST", body: JSON.stringify({ code }) })).json(),
  content: async (linkId: string, token: string): Promise<Resolved> => (await call(f, `/patient-links/${enc(linkId)}/content`, { token })).json(),
  document: async (linkId: string, token: string): Promise<Blob> => (await call(f, `/patient-links/${enc(linkId)}/document`, { token })).blob(),
  // IDC-015 / COM-044: Core's secure-link calls (see the header). Limits, lock and expiry are Core's; nothing is kept here.
  coreLinkOtp: async (token: string): Promise<void> => { await call(f, `/public/links/${enc(token)}/otp`, { method: "POST" }); },
  coreLinkOpen: async (token: string, otp: string): Promise<Resolved> => {
    const r = (await (await call(f, `/public/links/${enc(token)}/open`, { method: "POST", body: JSON.stringify({ otp }) })).json()) as { fileUrl?: string | null; mime?: string | null; packageCard?: PackageCard | null; dataExport?: DataExportFile | null };
    return r.packageCard ? { kind: "package", card: r.packageCard } : r.dataExport ? { kind: "dataExport", file: r.dataExport }
      : r.fileUrl ? { kind: "file", url: r.fileUrl, mime: r.mime ?? "application/octet-stream" } : { kind: "unsupported" };
  },
  proxyInvite: async (token: string): Promise<ProxyInvite> => (await call(f, `/proxy-invites/${enc(token)}`)).json(),
  proxyOtp: async (token: string): Promise<void> => { await call(f, `/proxy-invites/${enc(token)}/otp`, { method: "POST" }); },
  proxyAccept: async (token: string, otp: string, scope: ProxyScope): Promise<{ status: string; scope: ProxyScope }> =>
    (await call(f, `/proxy-invites/${enc(token)}/accept`, { method: "POST", body: JSON.stringify({ otp, scope }) })).json(),
  profileClaim: async (token: string): Promise<ProfileClaim> => (await call(f, `/me/profile-claims/${enc(token)}`)).json(),
  profileClaimOtp: async (token: string): Promise<void> => { await call(f, `/me/profile-claims/${enc(token)}/otp`, { method: "POST" }); },
  claimProfile: async (token: string, otp: string, keepGuardianScope: KeepScope): Promise<{ claimed: boolean; keptScope: KeepScope }> =>
    (await call(f, `/me/profile-claims/${enc(token)}`, { method: "POST", body: JSON.stringify({ otp, keepGuardianScope }) })).json(),
  // CLN-023: public Rx verification (no sign-in; the token is the signed QR payload) and the keys an offline check uses
  rxVerify: async (token: string): Promise<RxVerification> => (await call(f, `/public/rx/verify/${enc(token)}`)).json(),
  rxKeys: async (): Promise<Jwks> => (await call(f, "/public/rx/keys")).json(),
  teleSession: async (token: string): Promise<TeleSession> => (await call(f, `/public/tele/${enc(token)}`)).json(),
  teleDeviceCheck: async (token: string): Promise<void> => { await call(f, `/public/tele/${enc(token)}/device-check`, { method: "POST" }); },
  // PHL-049: public lab report verify (the QR on the report PDF)
  labVerify: async (code: string): Promise<LabVerification> => (await call(f, `/public/lab/verify/${enc(code)}`)).json(),
  exportLink: async (token: string): Promise<ExportLink> => (await call(f, `/public/exports/${enc(token)}`)).json(),
  exportOtp: async (token: string): Promise<void> => { await call(f, `/public/exports/${enc(token)}/otp`, { method: "POST" }); },
  exportDownload: async (token: string, otp: string): Promise<Blob> =>
    (await call(f, `/public/exports/${enc(token)}/download`, { method: "POST", body: JSON.stringify({ otp }) })).blob(),
  reportLink: async (token: string): Promise<ReportLink> => (await call(f, `/public/report-links/${enc(token)}`)).json(),
  reportOtp: async (token: string): Promise<void> => { await call(f, `/public/report-links/${enc(token)}/otp`, { method: "POST" }); },
  reportDownload: async (token: string, otp: string): Promise<Blob> =>
    (await call(f, `/public/report-links/${enc(token)}/download`, { method: "POST", body: JSON.stringify({ otp }) })).blob(),
  decide: async (consentId: string, token: string, decision: "approve" | "decline", artefactHash: string, key: string): Promise<{ status: string }> =>
    (await call(f, `/exchange/consents/${enc(consentId)}/patient-decision`, { method: "POST", token, idempotencyKey: key, body: JSON.stringify({ decision, artefactHash }) })).json(),
});

/** "Plain language" labels: known codes come from the catalogue (cat_*, purpose_*), anything else is shown as the clinic wrote it. */
export function labelOf(prefix: "cat" | "purpose", code: string, messages: Record<string, string>): string {
  return messages[`${prefix}_${code}`] ?? code.replace(/_/g, " ");
}

export const DOC_INLINE = (contentType: string) => (contentType.startsWith("image/") ? "image" : contentType === "application/pdf" ? "pdf" : "other");
