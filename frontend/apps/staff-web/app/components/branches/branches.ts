import { formatMoney, formatNumber } from "@nabd/i18n";
// PLT-022: the owner's branches model (GET/POST /v1/owner/branches, retry of a stopped job). Pure: unit-tested directly.
export type Branch = { tenantId: string; name: string; branchCode: string | null; status: string; region: string; timezone: string };
export type Step = { stepName: string; status: string };
export type BranchJob = { provisioningJobId: string; branchTenantId: string; name: string; branchCode: string; status: string; failedStep: string | null; steps: Step[] };
export type BranchList = { items: Branch[]; jobs: BranchJob[]; branchLimit: number | null; branchesInUse: number };

/** Same list and order as the server's ConfigBundle.SECTIONS. Patients, staff and clinical data are never copied. */
export const SECTIONS = ["departments", "charges", "policies", "roles", "templates", "hours"] as const;
export type Section = (typeof SECTIONS)[number];

/** Must equal OwnerBranchService.stepUpTarget: the MFA confirmation is good for this branch code only. */
export const stepUpTarget = (branchCode: string) => `branch-add:${branchCode.toLowerCase()}`;

/** Same rule as the server: 2 to 20 letters, digits or hyphens, not starting with a hyphen. */
export const codeOk = (code: string) => /^[A-Za-z0-9][A-Za-z0-9-]{1,19}$/.test(code);

/** The plan's branches are all in use (a job that has not made its clinic yet holds a place too). */
export const atLimit = (l: Pick<BranchList, "branchLimit" | "branchesInUse">) => l.branchLimit != null && l.branchesInUse >= l.branchLimit;

/** A job is still moving: keep polling for progress. A failed one waits for the owner's retry. */
export const moving = (jobs: BranchJob[]) => jobs.some((j) => j.status === "queued" || j.status === "running");

export const progress = (j: BranchJob) => ({ done: j.steps.filter((s) => s.status === "done").length, total: j.steps.length });

export type Draft = { name: string; branchCode: string; address: string; timezone: string; copyFromTenantId: string; copy: Section[] };

/** The wizard's step 1 and 2 are complete. */
export const draftOk = (d: Draft) => d.name.trim().length > 0 && codeOk(d.branchCode) && d.address.trim().length > 0 && d.timezone.length > 0 && d.copyFromTenantId.length > 0;

/** PLT-022: only a job that stopped on a failed step waits on the owner (retry or cancel); a moving one is left alone. */
export const cancellable = (j: Pick<BranchJob, "status">) => j.status === "failed";
/** The job was undone completely (cancelled, or a fatal failure): nothing to retry, the branch can be added again. */
export const undone = (j: Pick<BranchJob, "status">) => j.status === "rolled_back";

// PLT-025: GET /v1/owner/branches/summary?range=today|d7|d30 (OPS-010 rollups only) and PUT /v1/organization/branches/{id}/billing-settings.
export const RANGES = ["today", "d7", "d30"] as const;
export type Range = (typeof RANGES)[number];
export type SummaryBranch = { tenantId: string; label: string; visits: number; revenueMinor: number; currency: string | null; noShows: number; medianWaitMin: number | null };
export type Summary = { date: string; range: string; from: string; branches: SummaryBranch[]; total: Omit<SummaryBranch, "tenantId" | "label"> };

/** Minor units (paise, halalas) to a currency string in the user's locale (FEF-037 context); no currency (mixed) shows the bare number. */
export function formatMinor(minor: number, currency: string | null): string {
  return currency ? formatMoney(minor, currency, { minor: true }) : formatNumber(minor / 100);
}

export type BillingDraft = { taxMode: "group" | "own"; stateCode: string; gstin: string };
/** Same rules as the server's request: 2-digit state code; 15-character GSTIN that starts with that state code. */
export const stateCodeOk = (c: string) => /^[0-9]{2}$/.test(c);
export const gstinOk = (g: string, stateCode: string) => /^[0-9A-Za-z]{15}$/.test(g) && g.startsWith(stateCode);
export const billingOk = (b: BillingDraft) => stateCodeOk(b.stateCode) && (b.taxMode === "group" || gstinOk(b.gstin.trim(), b.stateCode));
export const billingBody = (b: BillingDraft) => ({ taxMode: b.taxMode, stateCode: b.stateCode, ...(b.taxMode === "own" ? { gstin: b.gstin.trim().toUpperCase() } : {}) });
