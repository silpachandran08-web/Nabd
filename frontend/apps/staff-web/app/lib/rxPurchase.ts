// CLN-027: the doctor's "did the patient buy last time's medicines" badge. Pure; the server decides consent and what is shown.
export type PurchaseReport = { bought: string; where?: string | null };

const BOUGHT: Record<string, string> = { all: "all", some: "some", none: "none" };
const WHERE: Record<string, string> = { this_clinic: "this clinic", other_pharmacy: "other pharmacy", online: "online", unknown: "not sure" };

/** "Bought: some, other pharmacy"; "" when nothing was recorded (the server sends none without consent). */
export function purchaseLabel(r: PurchaseReport | null | undefined): string {
  const bought = r ? BOUGHT[r.bought] : undefined;
  if (!bought) return "";
  const where = r?.where ? WHERE[r.where] : undefined;
  return `Bought: ${bought}${where ? `, ${where}` : ""}`;
}
