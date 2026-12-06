"use client";

import { useCallback, useEffect, useState } from "react";
import Link from "next/link";
import { api, ApiError, errorText } from "./lib/api";
import { getPermissions, getStaffId, isOwner } from "./lib/session";
import { useHasMounted } from "./lib/useHasMounted";
import { ackBody, ackProblem, countdown, forMe, refusal, type CriticalAlert } from "./lib/labCritical";

// PHL-050: a red banner for the doctor until the critical result is acknowledged. Lives in the shell, above the route.
// shortcut: polls every 10 s (the 10 s alert target); the lab.critical SSE topic is published but not subscribed here yet. Plain English like the other lab screens.
const POLL_MS = 10_000;

export default function CriticalBanner() {
  const mounted = useHasMounted();
  const perms = mounted ? getPermissions() : [];
  const canSee = perms.includes("lab:view");
  const canAck = perms.includes("lab:order") || perms.includes("lab:validate");
  const [alerts, setAlerts] = useState<CriticalAlert[]>([]);
  const [now, setNow] = useState(() => Date.now());
  const [action, setAction] = useState<Record<string, string>>({});
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try { setAlerts(await api.get<CriticalAlert[]>("/lab/critical-alerts?status=open")); } catch { /* the next poll retries; a banner must not break the page */ }
  }, []);
  useEffect(() => {
    if (!canSee) return;
    void Promise.resolve().then(load);
    const poll = setInterval(() => void load(), POLL_MS);
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [canSee, load]);

  const mine = canSee ? forMe(alerts, getStaffId(), isOwner()) : [];
  if (mine.length === 0) return null;

  const acknowledge = async (a: CriticalAlert) => {
    const text = action[a.id] ?? "";
    const p = ackProblem(text);
    if (p) { setError(p); return; }
    try {
      await api.post(`/lab/critical-alerts/${a.id}/acknowledge`, ackBody(text));
      setError(null);
      await load();
    } catch (e) {
      setError((e instanceof ApiError ? refusal(e.status, typeof e.problem.type === "string" ? e.problem.type : e.code) : null) ?? errorText(e, "Couldn't acknowledge. Try again."));
      void load();
    }
  };

  return (
    <div role="alert" data-testid="critical-banner" style={{ padding: "12px 16px", background: "var(--nb-danger-tint)", color: "var(--nb-danger-500)", borderBlock: "2px solid var(--nb-danger-500)", display: "grid", gap: 8 }}>
      {mine.map((a) => (
        <div key={a.id} style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 12 }}>
          <strong>Critical result: {a.testName ?? "test"} {a.value ?? ""} {a.unit ?? ""}</strong>
          <span>acknowledge within {countdown(a.ackDeadline, now)}</span>
          {canAck && (
            <>
              <input aria-label="Action taken" placeholder="Action taken" value={action[a.id] ?? ""} onChange={(e) => setAction({ ...action, [a.id]: e.target.value })} style={{ minBlockSize: 44, paddingInline: 8, flex: "1 1 220px" }} />
              <button type="button" onClick={() => void acknowledge(a)} style={{ minBlockSize: 44, paddingInline: 16, fontWeight: 600 }}>Acknowledge</button>
            </>
          )}
          {perms.includes("lab:validate") && <Link href="/lab/validate" style={{ color: "inherit", textDecoration: "underline" }}>Open call log</Link>}
        </div>
      ))}
      {error && <span role="status">{error}</span>}
    </div>
  );
}
