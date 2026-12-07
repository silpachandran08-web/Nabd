// FEF-027: document.title per route, '<Page> · <Clinic> · Nabd'. Pure so it is unit-tested.
// FEF-040: the names below are the English text of shell.pages.<pageKey>; RouteChrome passes the translator.
export const PAGES: [prefix: string, name: string][] = [
  ["/arrivals", "Today"], ["/schedule", "Queue & Appointments"], ["/patients", "Patients"], ["/consult", "Consultation"],
  ["/pharmacy", "Pharmacy"], ["/billing", "Billing"], ["/checkout", "Checkout"], ["/packages", "Treatment Packages"],
  ["/staff", "Staff & Access"], ["/reports", "Reports"], ["/setup", "Setup"], ["/account", "My account"],
  ["/my-day", "My Day"], ["/solo/consult", "Consult summary"], ["/solo", "Today"], ["/my-schedule", "My Schedule"], ["/prescriptions", "Prescriptions"], ["/encounters", "Encounters"],
  ["/follow-ups", "Follow-ups"], ["/nursing", "Nursing"], ["/overview", "Overview"], ["/compliance", "Support access"],
  ["/documents", "Documents"], ["/security", "Security"], ["/login", "Sign in"], ["/accept-invite", "Accept invitation"], ["/signup", "Try Nabd"],
  ["/requests", "Booking requests"], ["/checkin", "Self check-in"], ["/display", "Display"], ["/messages", "WhatsApp inbox"], ["/results", "Results"],
  ["/inpatients", "Ward rounds"], ["/records", "Record requests"], ["/specialty", "Specialty workspace"], ["/recalls", "Recalls"], ["/tele", "Teleconsult"], ["/inbox", "Clinical inbox"], ["/lab", "Lab"],
  ["/owner", "Workspaces"], ["/platform", "Platform console"],
];

/** Catalogue key of a page prefix: "/solo/consult" -> "solo-consult". */
export const pageKey = (prefix: string) => prefix.slice(1).replace(/\//g, "-");
type Translate = (key: string, english: string) => string;

export function pageName(pathname: string | null, tr: Translate = (_k, en) => en): string {
  const p = pathname ?? "/";
  const hit = PAGES.find(([prefix]) => p === prefix || p.startsWith(`${prefix}/`));
  return hit ? tr(pageKey(hit[0]), hit[1]) : "Nabd";
}

export function routeTitle(pathname: string | null, clinic: string | null | undefined, tr?: Translate): string {
  const page = pageName(pathname, tr);
  return [page === "Nabd" ? null : page, clinic || null, "Nabd"].filter(Boolean).join(" · ");
}
