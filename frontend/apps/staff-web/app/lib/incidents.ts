// PLT-051: pure rules for the incident case console. The server computes each clock's state (running | red | overdue | met | met_late);
// the client only re-derives the countdown text between polls, and mirrors the server's 75% red threshold so a stale list still turns red.
export type IncidentClock = { key: "cert_in" | "dpdp_board"; dueAt: string; state: "running" | "red" | "overdue" | "met" | "met_late"; metAt?: string | null };
export const CLOCK_LABEL: Record<IncidentClock["key"], string> = { cert_in: "CERT-In report (6 h)", dpdp_board: "Data Protection Board (72 h)" };
export const RED_AT = 0.75; // mirrors IncidentClocks (server)

export function clockState(detectedAt: string, c: Pick<IncidentClock, "dueAt" | "state" | "metAt">, now: number): IncidentClock["state"] {
  if (c.metAt) return Date.parse(c.metAt) > Date.parse(c.dueAt) ? "met_late" : "met";
  const due = Date.parse(c.dueAt), start = Date.parse(detectedAt);
  if (now >= due) return "overdue";
  return (now - start) >= RED_AT * (due - start) ? "red" : "running";
}

/** "5h 12m left", "overdue by 1h 3m", "met", "met late". */
export function countdown(state: IncidentClock["state"], dueAt: string, now: number): string {
  if (state === "met") return "Filed in time";
  if (state === "met_late") return "Filed late";
  const ms = Date.parse(dueAt) - now;
  const abs = Math.abs(ms), h = Math.floor(abs / 3_600_000), m = Math.floor((abs % 3_600_000) / 60_000);
  const text = h > 0 ? `${h}h ${m}m` : `${m}m`;
  return ms >= 0 ? `${text} left` : `overdue by ${text}`;
}

/** The most urgent clock of a case, for the list chip: overdue, red, running, then settled ones. Null when the market has no clock. */
export function worstClock<T extends { state: IncidentClock["state"]; dueAt: string }>(clocks: readonly T[] | undefined): T | null {
  const rank = { overdue: 0, red: 1, running: 2, met_late: 3, met: 4 } as const;
  return [...(clocks ?? [])].sort((a, b) => rank[a.state] - rank[b.state] || Date.parse(a.dueAt) - Date.parse(b.dueAt))[0] ?? null;
}

/** Notification templates the server accepts (IncidentTemplates), by recipient: the form offers only valid combinations. */
export const NOTIFY_OPTIONS = [
  { recipientType: "regulator", templateId: "cert_in_report", channel: "regulator_form", label: "CERT-In report filed" },
  { recipientType: "regulator", templateId: "dpdp_board_notice", channel: "regulator_form", label: "Data Protection Board notice filed" },
  { recipientType: "tenant", templateId: "clinic_owner_incident_notice", channel: "email", label: "Email the clinic owners" },
  { recipientType: "patient", templateId: "patient_incident_notice", channel: "letter", label: "Patient notice sent (log only)" },
] as const;

export const SEVERITIES = ["low", "medium", "high", "critical"] as const;
/** A case can be closed only by the compliance DPO; super admins run the case but never see the control. */
export const canClose = (perms: readonly string[] | undefined, role: string | undefined) => !!perms?.includes("incidents:manage") && role === "compliance_dpo";
