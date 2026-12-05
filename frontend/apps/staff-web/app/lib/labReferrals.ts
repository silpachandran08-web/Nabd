// PHL-058: the lab's referral volumes (GET /reports/lab/referrals) and the sharing setting. Pure helpers, unit-tested in
// tests/unit/w15-phl058-lab-referrals.test.mjs. Revenue is the list price of the tests, before discount and tax.

export type ReferralRow = { doctorId: string; name: string; regNo?: string | null; shareReports: boolean; email?: string | null; phone?: string | null; orders: number; tests: number; revenue: number };
export type ReferralReport = { from: string; to: string; rows: ReferralRow[]; totalOrders: number; totalTests: number; totalRevenue: number };

/** The first and last day of a YYYY-MM month as the report's from/to (inclusive days). */
export function monthRange(month: string): { from: string; to: string } {
  const [y, m] = month.split("-").map(Number);
  const last = new Date(Date.UTC(y, m, 0)).getUTCDate();
  return { from: `${month}-01`, to: `${month}-${String(last).padStart(2, "0")}` };
}

/** Two decimals; the server already rounded the sum, this only prints it. */
export const amt = (n: number): string => n.toFixed(2);

/** Neutralise spreadsheet formula injection and quote cells that need it. */
export function csvCell(v: string | number): string {
  let t = String(v ?? "");
  if (typeof v === "string" && /^[=+\-@\t\r]/.test(t)) t = `'${t}`;
  return /[",\n\r]/.test(t) ? `"${t.replace(/"/g, '""')}"` : t;
}

/** The CSV of the table, with a totals line. */
export function referralsCsv(r: ReferralReport): string {
  const head = ["Referring doctor", "Registration no", "Orders", "Tests", "Revenue"];
  const rows = r.rows.map((x) => [x.name, x.regNo ?? "", x.orders, x.tests, amt(x.revenue)]);
  const total = ["Total", "", r.totalOrders, r.totalTests, amt(r.totalRevenue)];
  return [head, ...rows, total].map((row) => row.map(csvCell).join(",")).join("\r\n");
}

/** The PUT /lab/referring-doctors/{id}/sharing body; blank contact becomes absent. Null when sharing is on with no way to reach the doctor. */
export function sharingBody(on: boolean, email: string, phone: string): { shareReports: boolean; email?: string; phone?: string } | null {
  const e = email.trim(), p = phone.trim();
  if (on && !e && !p) return null;
  return { shareReports: on, ...(e ? { email: e } : {}), ...(p ? { phone: p } : {}) };
}
