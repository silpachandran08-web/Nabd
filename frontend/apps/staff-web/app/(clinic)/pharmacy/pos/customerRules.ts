// PHL-033: the counter's customer chip. Pure rules (unit-tested): when a lookup is worth asking, what a new customer needs,
// and when the H1 register needs an address. The server owns everything else (masking, last purchases, consent record).
import { classBadge } from "../../../lib/pharmacyRules.ts";
import type { CartLine } from "./posCart.ts";

export type Purchase = { invoiceId: string; invoiceNumber: string; purchasedAt: string; total: number; items: string[] };
export type Customer = { patientId: string; name: string; phoneMasked: string; hasAddress: boolean; lastPurchases: Purchase[] };
export const CONSENT_BASES = ["consent", "contract", "legal_obligation"] as const;
export type ConsentBasis = (typeof CONSENT_BASES)[number];

const MIN = 3;

/** A phone fragment or a name fragment of at least 3 characters; anything shorter is not sent (the server answers an empty list anyway). */
export function worthLooking(q: string): boolean {
  const s = q.trim();
  if (/^[0-9+()\-\s]+$/.test(s)) return s.replace(/\D/g, "").length >= MIN;
  return [...s].filter((c) => /\p{L}/u.test(c)).length >= MIN; // letters of any script (Arabic has no case)
}

/** The first thing wrong with the add-customer form, or null: only name and phone are needed, plus the notice shown and a stated basis. */
export function customerProblem(f: { name: string; phone: string; basis: string; noticeShown: boolean }): "needName" | "needPhone" | "needBasis" | "needNotice" | null {
  if (!f.name.trim()) return "needName";
  if (f.phone.replace(/\D/g, "").length < 6) return "needPhone";
  if (!(CONSENT_BASES as readonly string[]).includes(f.basis)) return "needBasis";
  if (!f.noticeShown) return "needNotice";
  return null;
}

/** The address is asked only when an H1 item is in the cart and the chosen customer has none on file. */
export function needsAddress(cart: CartLine[], customer: Customer | null): boolean {
  return !!customer && !customer.hasAddress && cart.some((l) => classBadge(l.item.scheduleClass) === "H1");
}

/** "INV-000123 · Paracetamol, Cough syrup" for the last-purchases list. */
export function purchaseText(p: Purchase): string {
  return `${p.invoiceNumber} · ${p.items.join(", ")}`;
}
