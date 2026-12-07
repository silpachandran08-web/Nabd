"use client";
// FEF-052: the one badge resolver. Reads the queries the screens themselves share (FEF-015/016), so the live applier (SSE,
// FEF-020) patches the same cache entries and a badge follows a count change without a reload.
import { useEffect } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { adminOrdersQuery, doctorQueueQuery, labInboxQuery, prefix, queueQuery, recallCallbacksQuery, stockAlertsQuery } from "../lib/query";
import { badgeCount } from "../lib/stockAlerts";
import { selfStaffId } from "../lib/doctorQueries";
import type { BadgeSource, RoleContext } from "./navRegistry";

// Same "waiting" bucket as the Arrivals page's own tab counts (arrivals/page.tsx bucketOf).
export const WAITING_STATUSES = ["checked_in", "waiting", "billing_pending", "vitals_pending", "vitals_done"];
const count = <T,>(rows: T[] | undefined, keep: (r: T) => boolean) => (Array.isArray(rows) ? rows.filter(keep).length : undefined);

export function useNavBadges(role: RoleContext | null, perms: readonly string[], pathname: string | null, refresh = true) {
  const me = role ? selfStaffId() : "";
  const doctor = role === "doctor" || role === "solo"; // FEF-056: the solo Today badge is the doctor's own waiting count
  const q = perms.includes("queue:view");
  const reception = useQuery({ ...queueQuery(), enabled: (role === "reception" || role === "owner" || role === "billing" || role === "solo") && q }).data; // FEF-058/057/056: owner, billing and solo navs show the same counts
  const priority = useQuery({ ...queueQuery(true), enabled: role === "nurse" && q }).data;
  const admin = useQuery({ ...adminOrdersQuery(), enabled: role === "nurse" && perms.includes("nursing:view") }).data;
  const mine = useQuery({ ...doctorQueueQuery(me), enabled: doctor && !!me && q }).data;
  const stockAlerts = useQuery({ ...stockAlertsQuery(), enabled: role === "pharmacist" && perms.includes("pharmacy:view") }).data; // PHL-008; External mode answers 4xx: no badge
  // FEF-054: Results = reports the doctor has not seen; Recalls = unanswered callbacks (a doctor without queue:edit sees only their own).
  // No endpoint counts Record requests yet (records stays unbadged, see the FEF-054 report). A 4xx just leaves the badge off.
  const results = useQuery({ ...labInboxQuery(), enabled: role === "doctor" && perms.includes("clinical:view") }).data;
  const recalls = useQuery({ ...recallCallbacksQuery(perms.includes("queue:edit") ? undefined : me || undefined), enabled: role === "doctor" && q && (perms.includes("queue:edit") || !!me) }).data;
  const qc = useQueryClient();
  // Refresh on every navigation as before; a newer refresh cancels a slower one still in flight (FEF-004).
  useEffect(() => {
    if (!refresh) return; // a second caller (ShellHotkeys) must not cancel and re-issue the sidebar's refetch
    void qc.refetchQueries({ queryKey: prefix("queue"), type: "active" });
    void qc.refetchQueries({ queryKey: adminOrdersQuery().queryKey, type: "active" });
    void qc.refetchQueries({ queryKey: prefix("lab"), type: "active" });
    void qc.refetchQueries({ queryKey: prefix("recalls"), type: "active" });
  }, [pathname, qc, refresh]);
  const badges: Record<BadgeSource, number | undefined> = {
    waiting: count(reception, (r) => WAITING_STATUSES.includes(r.status ?? "")),
    checkout: count(reception, (r) => r.status === "checkout_pending"),
    myday: count(mine, (r) => (!r.doctorId || r.doctorId === me) && WAITING_STATUSES.includes(r.status ?? "")),
    "nurse-priority": count(priority, () => true),
    "triage-urgent": count(priority, (r) => !r.priorityAcknowledgedAt), // a raised flag nobody has acknowledged yet (FEF-055)
    "nurse-admin": count(admin, (o) => o.status === "not_started"),
    "stock-alerts": badgeCount(stockAlerts?.counts),
    results: results && typeof results.unread === "number" ? results.unread : undefined,
    recalls: recalls && Array.isArray(recalls.items) ? recalls.items.length : undefined, // a further page (nextCursor) is not counted

  };
  return { badges, me, mine };
}
