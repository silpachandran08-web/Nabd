// ADM-018: rows of the "Multi-facility doctors" tab. A doctor's Practitioner identity (IDC-037) is shared by every facility, so her council
// registrations are verified once. Only people with a linked Practitioner appear; how many other facilities she works at is not shown because
// no affiliation store exists yet (ADR-08 decision pending).
import { registrationBadge, type RegistrationBadge, type StaffRegistrations } from "./registrationBadge.ts";

type S = { id: string; name: string; status: string };
export type DoctorRow = { staffId: string; name: string; status: string; registrations: StaffRegistrations["registrations"]; badge: RegistrationBadge | null };

export function doctorRows(staff: S[], regs: StaffRegistrations[]): DoctorRow[] {
  const byStaff = new Map(regs.map((r) => [r.staffId, r.registrations]));
  return staff.filter((s) => byStaff.has(s.id) && s.status !== "invited")
    .map((s) => ({ staffId: s.id, name: s.name, status: s.status, registrations: byStaff.get(s.id) ?? [], badge: registrationBadge(byStaff.get(s.id)) }))
    .sort((a, b) => a.name.localeCompare(b.name));
}
