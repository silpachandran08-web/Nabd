// FIN-022: the gateway section of day close, pure parts. Unit-tested in tests/unit/in1-fin022-settlement.test.mjs.
// Types mirror Fin022Settlements in the OpenAPI document; swap them for the generated ones once the client is regenerated.

export type GatewayDayClose = {
  collectedMinor: number; collectedCount: number; refundedMinor: number; settledNetMinor: number; settlements: number; exceptions: number; unsettled: number;
};
export type SettlementItem = {
  settlementId: string; provider: string; date: string; currency: string; grossMinor: number; feesMinor: number; taxOnFeesMinor: number; netMinor: number; matched: number; exceptions: number;
};
export type SettlementLine = {
  lineId: string; gatewayRef: string; kind: "payment" | "refund" | "adjustment"; amountMinor: number; feeMinor: number; taxMinor: number;
  matchStatus: "matched" | "mismatch" | "unknown" | "pending"; paymentId: string | null; nabdAmountMinor: number | null;
};
export type UnsettledPayment = { paymentId: string; invoiceId: string; provider: string; gatewayRef: string; method: string; amountMinor: number; currency: string; recordedAt: string };

/** Only the Owner side sees it: the same two grants the settlement endpoints need (reports:view and billing:approve). Absent, not disabled. */
export const canSeeSettlements = (permissions: string[]) => permissions.includes("reports:view") && permissions.includes("billing:approve");

/** Money reaches the screen in minor units; the formatter takes major units. shortcut: 2 decimals (INR, SAR), upgrade for a 3-decimal currency. */
export const minorToMajor = (minor: number) => minor / 100;

/** A day with no gateway money and no payouts shows nothing but the empty line. */
export const hasGatewayActivity = (g: GatewayDayClose) => g.collectedCount > 0 || g.settlements > 0 || g.unsettled > 0 || g.refundedMinor > 0;

export const needsAttention = (g: GatewayDayClose) => g.exceptions > 0 || g.unsettled > 0;

export const settlementsUrl = (day: string) => `/billing/settlements?from=${encodeURIComponent(day)}&to=${encodeURIComponent(day)}`;
export const linesUrl = (settlementId: string) => `/billing/settlements/${encodeURIComponent(settlementId)}/lines`;
export const UNSETTLED_URL = "/billing/settlements/unsettled";

/** Lines the owner has to act on: everything the matcher did not match. */
export const exceptionLines = (lines: SettlementLine[]) => lines.filter((l) => l.matchStatus !== "matched");

/** Net must equal gross less fees less tax on fees; a payout that does not tie is flagged, never silently shown. */
export const netTies = (s: Pick<SettlementItem, "grossMinor" | "feesMinor" | "taxOnFeesMinor" | "netMinor">) => s.grossMinor - s.feesMinor - s.taxOnFeesMinor === s.netMinor;
