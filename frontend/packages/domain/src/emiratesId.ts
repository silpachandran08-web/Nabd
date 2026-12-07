// ACC-036 pure helpers. Emirates ID = 784-YYYY-NNNNNNN-C: 15 digits, the last a Luhn check digit. The server re-checks everything.
const SHAPE = /^784-?\d{4}-?\d{7}-?\d$/;

/** The 15 digits when the shape and check digit are right, else null. */
export function normaliseEmiratesId(raw: string): string | null {
  const s = raw.trim();
  if (!SHAPE.test(s)) return null;
  const digits = s.replace(/\D/g, "");
  let sum = 0;
  for (let i = 0; i < digits.length; i++) {
    let d = Number(digits[digits.length - 1 - i]);
    if (i % 2 === 1) { d *= 2; if (d > 9) d -= 9; }
    sum += d;
  }
  return sum % 10 === 0 ? digits : null;
}

/** 784-YYYY-NNNNNNN-C for display. */
export const formatEmiratesId = (digits: string): string => `${digits.slice(0, 3)}-${digits.slice(3, 7)}-${digits.slice(7, 14)}-${digits.slice(14)}`;

export interface EmiratesCardFill { idNumber: string; name?: string; nameAr?: string; dob?: string; gender?: "female" | "male" | "other"; nationality?: string }

/** The card payload the desk bridge returns (JSON string). Returns null unless it carries a valid ID number. */
export function parseEmiratesCard(payload: string): EmiratesCardFill | null {
  let j: Record<string, unknown>;
  try { j = JSON.parse(payload) as Record<string, unknown>; } catch { return null; }
  if (!j || typeof j !== "object") return null;
  const str = (k: string) => (typeof j[k] === "string" ? (j[k] as string).trim() : "");
  const id = normaliseEmiratesId(str("idNumber"));
  if (!id) return null;
  const sex = str("sex").toLowerCase();
  const out: EmiratesCardFill = { idNumber: id };
  if (str("nameEn")) out.name = str("nameEn");
  if (str("nameAr")) out.nameAr = str("nameAr");
  if (/^\d{4}-\d{2}-\d{2}$/.test(str("dob"))) out.dob = str("dob");
  if (sex === "f" || sex === "female") out.gender = "female";
  else if (sex === "m" || sex === "male") out.gender = "male";
  else if (sex) out.gender = "other";
  if (str("nationality")) out.nationality = str("nationality");
  return out;
}
