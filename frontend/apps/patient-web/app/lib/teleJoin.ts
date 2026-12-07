// CLN-059: the pure part of the patient's video-consultation page (no React, so node:test covers it). The link is
// <patient-web>/tele/<tenantId>.<random>; the server answers with the doctor's name and registration number, the start and a state.

export type TeleState = "waiting_for_doctor" | "too_early" | "device_check" | "ready" | "ended";
export type TeleSession = {
  doctor: { name: string | null; registrationNo: string | null };
  startsAt: string | null; opensAt: string | null; state: TeleState; modality: "video" | "audio" | "text" | null; joinUrl: string | null;
};

/** What the route accepts as a token (anything else reads as an old link, without a call). */
export const TELE_TOKEN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[A-Za-z0-9_-]{20,100}$/;
export const isTeleToken = (t: string | null | undefined): t is string => typeof t === "string" && t.length <= 200 && TELE_TOKEN.test(t);

/** The join link is opened only when it is an https address: the partner's room, never a script or data URL. */
export const safeJoinUrl = (u: string | null | undefined): string | null => {
  try { return u && new URL(u).protocol === "https:" ? u : null; } catch { return null; }
};

/** The devices to ask the browser for in the check: audio always, camera only for a video visit. */
export const constraintsFor = (modality: TeleSession["modality"]): MediaStreamConstraints => ({ audio: true, video: modality === "video" });

/** How often the page asks again while it waits (ms); none once the call can be joined or has ended. */
export const pollMs = (s: TeleState): number | null => (s === "ready" || s === "ended" ? null : 20_000);
