"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "./api";
import { can } from "./permissions";
import { useLiveRefresh } from "./live";
import { usePolling } from "./usePolling";

// CLN-015: how many results wait for this doctor (the My Day badge). Same endpoint as the inbox, one row asked for: the counts ride on every page.
// null = no clinical:view (the row is absent); "unavailable" = the read failed (say so, not 0).
export type ResultsCounts = { newCount: number; criticalCount: number } | "unavailable" | "loading" | null;

export function useResultsCounts(): ResultsCounts {
  const allowed = can("clinical:view");
  const [counts, setCounts] = useState<ResultsCounts>(allowed ? "loading" : null);
  const seq = useRef(0);
  const load = useCallback(async () => {
    if (!allowed) return;
    const my = ++seq.current;
    try {
      const p = await api.get<{ newCount: number; criticalCount: number }>("/clinical/results-inbox?filter=new&limit=1");
      if (my === seq.current) setCounts({ newCount: p.newCount, criticalCount: p.criticalCount });
    } catch (e) {
      if (my === seq.current && !(e instanceof ApiError && e.status === 401)) setCounts((c) => (c === "loading" ? "unavailable" : c)); // a failed refetch keeps the last number
    }
  }, [allowed]);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);
  useLiveRefresh(["results-inbox"], load);
  usePolling(load, 30_000);
  return counts;
}
