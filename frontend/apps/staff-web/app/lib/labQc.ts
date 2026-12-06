// PHL-054: daily QC shapes and the pure rules of the QC tab (unit-tested in tests/unit/w17-phl054-lab-qc.test.mjs).
// The server owns the Westgard rules and the block; the screen enters values, draws the Levey-Jennings chart and records the corrective action.

export type QcTarget = { testId: string; testName?: string | null; level: number; mean: number; sd: number };
export type QcLot = { id: string; material: string; lotNo: string; expiry?: string | null; targets: QcTarget[] };
export type QcPoint = { runId: string; runAt: string; level: number; value: number; z: number; rules: string[]; status: "accept" | "warn" | "reject" };
export type QcChart = { testId: string; lotId: string; targets: QcTarget[]; points: QcPoint[] };
export type QcViolation = { id: string; runId: string; testId: string; testName: string; rule: string; status: "warn" | "reject"; correctiveAction?: string | null; resolvedAt?: string | null; runAt: string };
export type QcEvaluation = { testId: string; status: "accept" | "warn" | "reject"; rule?: string | null; rules: string[] };

export const SD_LINES = [-3, -2, -1, 0, 1, 2, 3] as const;
const RULE_WORDS: Record<string, string> = {
  "1-2s": "one value beyond 2 SD (warning)", "1-3s": "one value beyond 3 SD (random error)", "2-2s": "two values beyond 2 SD on the same side (systematic error)",
  "R-4s": "two levels more than 4 SD apart (random error)", "4-1s": "four values beyond 1 SD on the same side (systematic error)", "10x": "ten values on the same side of the mean (systematic error)",
};
export const ruleText = (rule: string): string => `${rule}: ${RULE_WORDS[rule] ?? "rule broken"}`;

/** Y position (0 top .. height bottom) of a z-score, clamped to the chart's +-4 SD frame. */
export const yOf = (z: number, height: number): number => height / 2 - (Math.max(-4, Math.min(4, z)) / 4) * (height / 2);

/** Points of one level, as chart coordinates, with the rule marks. x spreads the points evenly. */
export function chartModel(points: QcPoint[], level: number, width: number, height: number) {
  const mine = points.filter((p) => p.level === level);
  const step = mine.length > 1 ? width / (mine.length - 1) : 0;
  return mine.map((p, i) => ({ runId: p.runId, x: mine.length > 1 ? i * step : width / 2, y: yOf(p.z, height), status: p.status, rules: p.rules, value: p.value }));
}

/** Why the entry cannot be sent yet, or null. Values are text from the inputs. */
export function entryProblem(lotId: string, rows: { testId: string; level: number; value: string }[]): string | null {
  if (!lotId) return "Choose a QC lot.";
  const filled = rows.filter((r) => r.value.trim() !== "");
  if (filled.length === 0) return "Enter at least one QC value.";
  return filled.some((r) => !Number.isFinite(Number(r.value))) ? "A QC value is not a number." : null;
}

export const runBody = (lotId: string, rows: { testId: string; level: number; value: string }[]) => ({
  lotId, results: rows.filter((r) => r.value.trim() !== "").map((r) => ({ testId: r.testId, level: r.level, value: Number(r.value) })),
});

export const correctiveProblem = (action: string): string | null => (action.trim() ? null : "Say what corrective action was taken.");

/** The outcome line after a run: the worst status first. */
export function runSummary(evals: QcEvaluation[]): { tone: "ok" | "warn" | "error"; text: string } {
  const bad = evals.filter((e) => e.status === "reject");
  if (bad.length) return { tone: "error", text: `QC rejected (${bad.map((e) => e.rule).join("; ")}). Validation is blocked for those analytes until a corrective action is recorded and a run passes.` };
  const warn = evals.filter((e) => e.status === "warn");
  return warn.length ? { tone: "warn", text: "Run accepted with a 1-2s warning: watch the next run." } : { tone: "ok", text: "Run accepted." };
}
