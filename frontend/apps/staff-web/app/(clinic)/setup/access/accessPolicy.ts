// IDC-029: Settings > Privacy & access. Pure model: the policy as the server sends it, the department matrix and the sensitive rows.
// The server re-checks every rule (422 floor-rule, If-Match 412); this only keeps the screen from offering what it will refuse.
export const MODES = ["ALL_DEPARTMENTS", "SAME_DEPT_PLUS_REFERRED", "CARE_TEAM_ONLY"] as const;
export type Mode = (typeof MODES)[number];
export type Policy = {
  visibilityMode: Mode; doctorOwnPatientsDefault: boolean; breakGlassRoles: string[]; breakGlassMinutes: number;
  exchangeApproverFallback: string; approvalSlaMinutes: number; policyVersion: number;
};
export type Effect = "allow" | "deny";
export type Cell = { viewerDepartmentId: string; sourceDepartmentId: string; effect: Effect };
export type Viewers = "care_team" | "author_only";
export type Rule = { category: string; departmentIds: string[]; viewers: Viewers };
export type Full = { policy: Policy; cells: Cell[]; rules: Rule[] };
export type Simulation = { decision: "Permit" | "Deny"; determiningPolicies: string[]; explanation: string };

/** Same set as AccessPolicyService.CATEGORIES. Sensitive rows are a platform rule: never visible to everyone, only tightened. */
export const CATEGORIES = ["mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence"] as const;
/** Widest first: a rule may only move to the right (a tightening); there is no "everyone" option. */
export const VIEWER_ORDER: readonly Viewers[] = ["care_team", "author_only"];

export type CellChoice = Effect | "default";
export const cellChoice = (cells: Cell[], viewer: string, source: string): CellChoice =>
  cells.find((c) => c.viewerDepartmentId === viewer && c.sourceDepartmentId === source)?.effect ?? "default";

/** Set one matrix cell; "default" removes the override. A department never overrides itself. */
export function setCell(cells: Cell[], viewer: string, source: string, choice: CellChoice): Cell[] {
  if (viewer === source) return cells;
  const rest = cells.filter((c) => !(c.viewerDepartmentId === viewer && c.sourceDepartmentId === source));
  return choice === "default" ? rest : [...rest, { viewerDepartmentId: viewer, sourceDepartmentId: source, effect: choice }];
}

/** Rule for one category as shown: the stored one, else the platform default (care team). */
export const ruleFor = (rules: Rule[], category: string): Rule => rules.find((r) => r.category === category) ?? { category, departmentIds: [], viewers: "care_team" };

/** True when moving `from` to `to` loosens the rule (not allowed). */
export const loosens = (from: Viewers, to: Viewers) => VIEWER_ORDER.indexOf(to) < VIEWER_ORDER.indexOf(from);

/** Set one category's viewers; a loosening is ignored. Only rules that differ from the platform default are sent. */
export function setViewers(rules: Rule[], category: string, viewers: Viewers): Rule[] {
  const cur = ruleFor(rules, category);
  if (loosens(cur.viewers, viewers)) return rules;
  const rest = rules.filter((r) => r.category !== category);
  return viewers === "care_team" && cur.departmentIds.length === 0 ? rest : [...rest, { ...cur, viewers }];
}

export const sameCells = (a: Cell[], b: Cell[]) => {
  const k = (c: Cell) => `${c.viewerDepartmentId}|${c.sourceDepartmentId}|${c.effect}`;
  return a.length === b.length && new Set(a.map(k)).size === new Set([...a, ...b].map(k)).size;
};

export const policyChanged = (a: Policy, b: Policy) =>
  a.visibilityMode !== b.visibilityMode || a.doctorOwnPatientsDefault !== b.doctorOwnPatientsDefault || a.breakGlassMinutes !== b.breakGlassMinutes
  || a.approvalSlaMinutes !== b.approvalSlaMinutes || a.exchangeApproverFallback !== b.exchangeApproverFallback || a.breakGlassRoles.join() !== b.breakGlassRoles.join();

/** Same ranges as AccessPolicyService.changePolicy; null = fine. */
export function invalidPolicy(p: Policy): "minutes" | "sla" | "fallback" | null {
  if (!Number.isInteger(p.breakGlassMinutes) || p.breakGlassMinutes < 5 || p.breakGlassMinutes > 120) return "minutes";
  if (!Number.isInteger(p.approvalSlaMinutes) || p.approvalSlaMinutes < 15 || p.approvalSlaMinutes > 10080) return "sla";
  if (!p.exchangeApproverFallback.trim()) return "fallback";
  return null;
}
