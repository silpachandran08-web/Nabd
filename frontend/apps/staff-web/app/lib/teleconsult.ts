// CLN-058: pure rules of the video-consultation screens. They mirror the server's checks so the owner sees the problem before saving;
// the server stays the authority (402/403 module not in plan, 403 NOT_OWNER, 422 ACK_REQUIRED / out-of-range).
export const SLOT_MIN = 5;
export const SLOT_MAX = 120;

export type TeleDoctor = { doctorId: string; name: string; enabled: boolean; feeChargeCode: string | null; feeAmount: number | null; slotMinutes: number | null };
export type TeleSettings = { enabled: boolean; entitled: boolean; acknowledgedAt: string | null; ackVersion: string | null; requiredAckVersion: string; doctors: TeleDoctor[] };
export type DoctorForm = { enabled: boolean; feeChargeCode: string; slotMinutes: string };

export const toForm = (d: TeleDoctor): DoctorForm => ({ enabled: d.enabled, feeChargeCode: d.feeChargeCode ?? "", slotMinutes: d.slotMinutes == null ? "" : String(d.slotMinutes) });

/** An i18n key under queue.teleconsult.problem, or null when the doctor's form can be saved. A disabled doctor needs nothing. */
export function doctorProblem(f: DoctorForm): "fee" | "minutes" | null {
  if (!f.enabled) return null;
  if (!f.feeChargeCode.trim()) return "fee";
  const n = Number(f.slotMinutes);
  return Number.isInteger(n) && n >= SLOT_MIN && n <= SLOT_MAX ? null : "minutes";
}

export const toRequest = (f: DoctorForm) => ({
  enabled: f.enabled,
  feeChargeCode: f.feeChargeCode.trim() || null,
  slotMinutes: f.slotMinutes.trim() === "" ? null : Number(f.slotMinutes),
});

/** Switching on needs the obligations ticked; switching off never does. */
export const switchProblem = (turningOn: boolean, acknowledged: boolean): "ack" | null => (turningOn && !acknowledged ? "ack" : null);

type Row = { visitClass?: string | null; encounterClass?: string | null; holdExpiresAt?: string | null };

/** A video visit, from an appointment (visitClass) or a queue entry (encounterClass). Both come from Core; the generated client types do not carry them yet. */
export const isVideo = (r: object): boolean => {
  const x = r as Row;
  return x.visitClass === "teleconsult" || x.encounterClass === "teleconsult";
};

/** held = paid link still open (hold_expires_at set); booked = paid. */
export const videoState = (r: object): "awaitingPayment" | "booked" => ((r as Row).holdExpiresAt ? "awaitingPayment" : "booked");

/** Today's video visits, earliest first, cancelled ones left out. */
export function videoVisits<T extends { startTime: string; status: string }>(list: readonly T[]): T[] {
  return list.filter((a) => isVideo(a) && a.status !== "cancelled").sort((a, b) => a.startTime.localeCompare(b.startTime));
}
