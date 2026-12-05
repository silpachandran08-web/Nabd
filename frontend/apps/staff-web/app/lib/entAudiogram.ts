// CLN-054: the ENT audiogram grid (frequency x ear x air/bone, dB HL) and its chart points. Pure functions; the server repeats every rule.
export const FREQUENCIES = [250, 500, 1000, 2000, 3000, 4000, 6000, 8000] as const;
export const DB_MIN = -10;
export const DB_MAX = 120;
export type Ear = "left" | "right";
export type Conduction = "air" | "bone";
export type Threshold = { ear: Ear; conduction: Conduction; hz: number; db: number; masked: boolean };
export type CellKey = `${Ear}|${Conduction}|${number}`;

export const cellKey = (ear: Ear, conduction: Conduction, hz: number): CellKey => `${ear}|${conduction}|${hz}`;

/** The grid the form edits: one text value per cell, "" = not tested. */
export type Draft = Record<CellKey, { db: string; masked: boolean }>;

export function toDraft(thresholds: Threshold[]): Draft {
  const d: Draft = {};
  for (const t of thresholds) d[cellKey(t.ear, t.conduction, t.hz)] = { db: String(t.db), masked: t.masked };
  return d;
}

/** Cell paths that are not a whole number within -10..120 dB HL. */
export function invalidCells(d: Draft): CellKey[] {
  return (Object.keys(d) as CellKey[]).filter((k) => {
    const v = d[k].db.trim();
    if (v === "") return false;
    const n = Number(v);
    return !Number.isInteger(n) || n < DB_MIN || n > DB_MAX;
  });
}

/** The request body: only filled cells, in a stable order. */
export function toThresholds(d: Draft): Threshold[] {
  const out: Threshold[] = [];
  for (const ear of ["left", "right"] as const) for (const conduction of ["air", "bone"] as const) for (const hz of FREQUENCIES) {
    const c = d[cellKey(ear, conduction, hz)];
    if (c && c.db.trim() !== "") out.push({ ear, conduction, hz, db: Number(c.db), masked: c.masked });
  }
  return out;
}

export type ChartPoint = { x: number; y: number; hz: number; db: number; masked: boolean };

/** Chart coordinates for one ear and conduction: x by log2 of the frequency (0..1), y by dB HL (0 = -10 at the top, 1 = 120). Sorted by frequency. */
export function chartSeries(thresholds: Threshold[], ear: Ear, conduction: Conduction): ChartPoint[] {
  const lo = Math.log2(FREQUENCIES[0]);
  const span = Math.log2(FREQUENCIES[FREQUENCIES.length - 1]) - lo;
  return thresholds.filter((t) => t.ear === ear && t.conduction === conduction).sort((a, b) => a.hz - b.hz)
    .map((t) => ({ x: (Math.log2(t.hz) - lo) / span, y: (t.db - DB_MIN) / (DB_MAX - DB_MIN), hz: t.hz, db: t.db, masked: t.masked }));
}

/** Standard symbols: right air O (red), left air X (blue); bone uses < right and > left; masked cells use the boxed forms. */
export function symbol(ear: Ear, conduction: Conduction, masked: boolean): string {
  if (conduction === "air") return ear === "right" ? (masked ? "△" : "O") : (masked ? "□" : "X");
  return ear === "right" ? (masked ? "[" : "<") : (masked ? "]" : ">");
}
