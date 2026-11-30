// FIN-021: refund to the original payment and the booking deposit. Pure logic, shared by the screens and the unit test.

export type RefundAttempt = { gatewayRefundId: string; amount: number | string; status: "processing" | "processed" | "failed"; failureReason?: string | null; createdAt?: string; completedAt?: string | null };
export type RefundSource = { paymentId: string; method: string; gateway: boolean; allocated: number | string; refunded: number | string; processing: number | string; remaining: number | string; attempts: RefundAttempt[] };
export type RefundSources = { refundRequestId: string; currency: string; status: string; sources: RefundSource[] };

export type SourceChip = "processing" | "refunded" | "failed" | "toRefund";
export type SourceView = { chip: SourceChip; failureReason: string | null; remaining: number; toSource: boolean; cash: boolean };

const num = (v: number | string | null | undefined) => Number(v ?? 0);

/** What one refund-to payment shows: its chip, the last failure reason, and which buttons the desk gets (billing:approve only). */
export function sourceView(s: RefundSource, canApprove: boolean): SourceView {
  const remaining = num(s.remaining);
  const last = s.attempts.length ? s.attempts[s.attempts.length - 1] : null;
  const chip: SourceChip = num(s.processing) > 0 ? "processing" : remaining <= 0 ? "refunded" : last?.status === "failed" ? "failed" : "toRefund";
  const open = canApprove && remaining > 0;
  return { chip, failureReason: last?.status === "failed" ? last.failureReason ?? null : null, remaining, toSource: open && s.gateway, cash: open };
}

/** The deposit draft's problem, or null. The amount is in major units, above 0 when on, at most 1,000,000 (the server's range). */
export function depositProblem(enabled: boolean, amount: string): string | null {
  if (!/^\d{1,7}(\.\d{1,2})?$/.test(amount.trim())) return "Enter the deposit as a number, for example 200.";
  const a = Number(amount);
  if (a > 1_000_000) return "The deposit can be at most 1,000,000.";
  if (enabled && a <= 0) return "Set a deposit above 0 to turn deposits on.";
  return null;
}

/** The wording the patient sees with the deposit link (WhatsApp and the booking page). */
export function depositWording(amountText: string, windowHours: number): string {
  return `To confirm your appointment, please pay a booking deposit of ${amountText} using this link. `
    + `If you cancel at least ${windowHours} hour${windowHours === 1 ? "" : "s"} before your appointment, we refund it to your original payment method. `
    + "If you come, it is taken off your bill. If you miss the appointment without cancelling, it is kept as a no-show fee.";
}
