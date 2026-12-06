"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { api } from "./lib/api";
import { pickNotice, type MaintenanceNotice } from "./lib/maintenance";

const POLL_MS = 5 * 60 * 1000;

// PLT-060: planned-maintenance notice in the shell. The server returns only what this user may see (owners from announcement,
// staff from 1 h before); a failed fetch shows nothing, since a missing banner is not an error the user can act on.
export default function MaintenanceBanner() {
  const t = useTranslations("shell.maintenance");
  const locale = useLocale();
  const [notices, setNotices] = useState<MaintenanceNotice[]>([]);
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    let live = true;
    const load = () => api.get<{ notices: MaintenanceNotice[] }>("/maintenance-notices").then((r) => { if (live) setNotices(r.notices ?? []); }).catch(() => {});
    void load();
    const poll = setInterval(load, POLL_MS);
    const tick = setInterval(() => setNow(Date.now()), 60_000);
    return () => { live = false; clearInterval(poll); clearInterval(tick); };
  }, []);

  const n = pickNotice(notices, now);
  if (!n) return null;
  const fmt = (iso: string) => new Date(iso).toLocaleString(locale, { dateStyle: "medium", timeStyle: "short" });
  const key = n.live === "in_progress" ? "inProgress" : n.live;
  return (
    <div role="status" data-testid="maintenance-banner" data-phase={n.live}
      style={{ display: "flex", alignItems: "center", minBlockSize: 44, padding: "12px 16px", background: "var(--nb-warn-tint)", color: "var(--nb-warn-500)", borderBlockEnd: "1px solid var(--nb-border-default)" }}>
      {t(key, { start: fmt(n.startsAt), end: fmt(n.endsAt) })}
    </div>
  );
}
