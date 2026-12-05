// PLT-049: pure helpers for the retention panel (no React; tests/unit/plt049-retention.test.mjs). Matches GET /v1/privacy/retention
// and GET /v1/privacy/legal-holds. Periods are read only: the DPO sets them in the database, never through the app.
export type RetentionPolicy = {
  market: string; dataClass: string; retentionPeriod: string | null; floorPeriod: string | null; action: string; triggerEvent: string;
  legalBasis: string; needsLegalCheck: boolean; confirmed: boolean;
};
export type RetentionRun = { runAt: string; deleted: number; anonymised: number; skippedHold: number; errors: number; notices: number };
export type RetentionOverview = { market: string | null; policies: RetentionPolicy[]; lastRuns: RetentionRun[] };
export type LegalHold = { id: string; scope: "patient" | "tenant" | "case"; patientId: string | null; placedAt: string; placedBy: string; releasedAt: string | null };

export type PolicyState = "notSet" | "needsCheck" | "pendingConfirm" | "active";

/** notSet: no period stated anywhere (never acted on). needsCheck: a value is there but the DPO must check it. active: confirmed and running. */
export function policyState(p: RetentionPolicy): PolicyState {
  if (!p.retentionPeriod) return "notSet";
  if (p.confirmed) return "active";
  return p.needsLegalCheck ? "needsCheck" : "pendingConfirm";
}

export const TONE: Record<PolicyState, "neutral" | "warn" | "ok"> = { notSet: "neutral", needsCheck: "warn", pendingConfirm: "warn", active: "ok" };

export const openHolds = (holds: readonly LegalHold[]): LegalHold[] => holds.filter((h) => h.releasedAt === null);

export const loadProblem = (status: number): "forbidden" | "loadError" => (status === 403 ? "forbidden" : "loadError");

/** How many policies still wait for the DPO (a value to check, or no value). Shown as a banner count. */
export const waitingOnDpo = (policies: readonly RetentionPolicy[]): number => policies.filter((p) => policyState(p) !== "active").length;
