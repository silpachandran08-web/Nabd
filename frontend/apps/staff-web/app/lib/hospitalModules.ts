// HOS-002: pure helpers for the hospital module modes (GET /v1/hospital/modules). Unit-tested; the screens and the nav registry call these.
export type HospitalMode = "off" | "native" | "partner";
export const HOSPITAL_MODULES = ["ipd", "ot", "er", "radiology", "bloodbank", "cssd", "dietary", "stores", "mrd", "roster", "ambulance"] as const;
export type HospitalModule = (typeof HOSPITAL_MODULES)[number];
export type HospitalModuleItem = { module: HospitalModule; entitled: boolean; mode: HospitalMode; partnerConnectionId?: string | null; version: number };

/** The first path segment each hospital module's screens live under; a nav item for one is hidden while the module is off. */
export const HOSPITAL_ROUTE_MODULE: Record<string, HospitalModule> = {
  "/ward": "ipd", "/ipd": "ipd", "/ot": "ot", "/er": "er", "/emergency": "er", "/radiology": "radiology", "/blood-bank": "bloodbank",
  "/cssd": "cssd", "/dietary": "dietary", "/stores": "stores", "/mrd": "mrd", "/roster": "roster", "/ambulance": "ambulance",
};

/** True when the nav item may show. Unknown modes (not loaded, older server) never hide an item; an off module hides its screens. */
export function hospitalNavAllowed(href: string, items: readonly HospitalModuleItem[] | null): boolean {
  const path = href.split("?")[0];
  const module = Object.entries(HOSPITAL_ROUTE_MODULE).find(([p]) => path === p || path.startsWith(`${p}/`))?.[1];
  if (!module || !items) return true;
  const item = items.find((i) => i.module === module);
  return !item || item.mode !== "off";
}

/** The modes the segmented control offers: native is absent (not disabled) when the plan does not entitle the module. */
export function modeOptions(item: HospitalModuleItem): HospitalMode[] {
  return item.entitled ? ["off", "native", "partner"] : ["off", "partner"];
}

/** What the owner is told when the server refuses a change. */
export function changeErrorMessage(status: number, code: string | undefined, openCount?: number): string {
  if (status === 403 && code === "MODULE_NOT_ENTITLED") return "Your plan does not include this module. Open the plan page to add it.";
  if (status === 409 && code === "OPEN_RECORDS") return `Close the ${openCount ?? "open"} open record(s) of this module first.`;
  if (status === 422 && code === "PARTNER_CONNECTION_REQUIRED") return "Choose the connected partner system for this module.";
  return "The change could not be saved.";
}
