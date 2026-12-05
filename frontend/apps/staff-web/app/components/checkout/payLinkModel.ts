// FIN-020: pure rules of the checkout pay panel (UPI QR / payment link). No card data and no patient details ever pass through here.
export type IntentStatus = "created" | "paid" | "failed" | "expired";

export const POLL_MS = 3000; // the desk sees "paid" within 5 s of the webhook; the server also has a 15-minute poller for lost webhooks

/** The panel exists only for a staff member who may record payments, on an unpaid invoice, with a connected gateway (FIN-019 AC4). */
export function showPayPanel(o: { connected: boolean; canEdit: boolean; invoiceStatus: string; balance: number }): boolean {
  return o.connected && o.canEdit && o.balance > 0 && o.invoiceStatus !== "paid" && o.invoiceStatus !== "void";
}

/** Anything the server does not name is treated as still waiting, so an unknown status never shows a false "paid". */
export function normaliseStatus(s: string | undefined | null): IntentStatus {
  return s === "paid" || s === "failed" || s === "expired" ? s : "created";
}

export const isFinal = (s: IntentStatus): boolean => s !== "created";

/** A UPI deep link only: anything else from the server is not offered as a tap target. */
export function upiHref(payload: string | undefined | null): string | null {
  return payload && /^upi:\/\/pay\?/.test(payload) ? payload : null;
}
