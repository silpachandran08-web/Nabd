// PHL-057: lab front desk walk-in: the pure rules (unit-tested in tests/unit/s28-phl057-lab-front-desk.test.mjs).
// The server stays the authority on duplicates, tax and the total; these only give the answer before the desk presses Register.

/** One pick: a test (testIds = itself) or a panel (testIds = the tests it bills as one head). */
export type Pick = { kind: "test" | "panel"; id: string; code: string; name: string; price: number; testIds: string[] };
export type Match = { id: string; name: string; mrn: string; gender: string; ageYears: number };
export type NewPatient = { name: string; phone: string; ageYears: string; gender: string; confirmedNotDuplicate: boolean };
export type PayMethod = "cash" | "card" | "upi" | "other";
export const PAY_METHODS: PayMethod[] = ["upi", "cash", "card", "other"];
export type Placed = {
  orderId: string; reference: string; invoiceId: string; invoiceNumber: string; total: number; currency: string; patientId: string;
  referringDoctorId?: string | null; accessionsPending: number;
};

/** Registering a new patient from the lab desk is for adults; the server refuses younger (same rule as the paper import). */
export const MIN_NEW_PATIENT_AGE = 19;

/** The picks that would bill the same test twice: a test chosen twice, or inside a chosen panel, or in two chosen panels. */
export function duplicates(picks: Pick[]): { a: string; b: string }[] {
  const out: { a: string; b: string }[] = [];
  for (let i = 0; i < picks.length; i++) {
    for (let j = i + 1; j < picks.length; j++) {
      const shared = picks[i].testIds.some((id) => picks[j].testIds.includes(id));
      if (shared) out.push({ a: picks[i].name, b: picks[j].name });
    }
  }
  return out;
}

/** Whole paise, so a long list adds up exactly (the server still prices and taxes it). */
export function minor(price: number): number {
  return Math.round(price * 100);
}

export function totalMinor(picks: Pick[]): number {
  return picks.reduce((s, p) => s + minor(p.price), 0);
}

export function money(m: number): string {
  return (m / 100).toFixed(2);
}

export function newPatientError(p: NewPatient): "name" | "phone" | "age" | "minor" | "gender" | null {
  if (p.name.trim().length < 2) return "name";
  if (p.phone.replace(/\D/g, "").length < 7) return "phone";
  const age = Number(p.ageYears);
  if (p.ageYears.trim() === "" || !Number.isInteger(age) || age < 0 || age > 120) return "age";
  if (age < MIN_NEW_PATIENT_AGE) return "minor";
  if (!p.gender) return "gender";
  return null;
}

export type DeskState = { patientId: string | null; newPatient: NewPatient | null; referrerId: string | null; referrerName: string; picks: Pick[]; method: PayMethod; reference: string; pay: boolean; shareWithReferrer?: boolean };

/** Why Register cannot be pressed yet, or null. */
export function blocker(s: DeskState): "patient" | "newPatient" | "tests" | "duplicate" | null {
  if (!s.patientId && !s.newPatient) return "patient";
  if (!s.patientId && s.newPatient && newPatientError(s.newPatient)) return "newPatient";
  if (!s.picks.length) return "tests";
  if (duplicates(s.picks).length) return "duplicate";
  return null;
}

/** The POST /lab/walk-ins body. With pay, one payment of the whole bill (no amount: the server settles the total it computed, tax included). */
export function walkInBody(s: DeskState): Record<string, unknown> {
  const body: Record<string, unknown> = {
    items: s.picks.map((p) => (p.kind === "panel" ? { panelId: p.id } : { testId: p.id })),
  };
  if (s.patientId) body.patientId = s.patientId;
  else if (s.newPatient) {
    body.newPatient = {
      name: s.newPatient.name.trim(), phone: s.newPatient.phone.trim(), ageYears: Number(s.newPatient.ageYears), gender: s.newPatient.gender,
      ...(s.newPatient.confirmedNotDuplicate ? { confirmedNotDuplicate: true } : {}),
    };
  }
  const name = s.referrerName.trim();
  if (s.referrerId) body.referrer = { id: s.referrerId };
  else if (name) body.referrer = { name };
  // PHL-058: the patient's yes to sharing the report with the referrer (only meaningful with a referrer)
  if (s.shareWithReferrer && (s.referrerId || name)) body.shareWithReferrer = true;
  if (s.pay) body.payments = [{ method: s.method, ...(s.reference.trim() ? { reference: s.reference.trim() } : {}) }];
  return body;
}
