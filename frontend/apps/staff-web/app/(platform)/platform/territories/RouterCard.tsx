"use client";

import { useEffect, useState } from "react";
import styles from "./territories.module.css";
import { platformApi } from "../platformApi";

// PLT-063: GET /v1/platform/territories/fleet. Regional aggregates from the Control Plane, never patient-level values.
type Summary = { tenants: number; facilities: number; sloStatus: string; auditChain: { verifyRuns: number; verifyFailures: number };
  queueLag: { pending: number; dead: number; oldestPendingSeconds: number } };
type Cell = { cell: string; region: string | null; available: boolean; summary: Summary | null };
type Fleet = { controlPlaneAvailable: boolean; regions: Cell[] };

/** The global login router and fleet card: each region cell available or unavailable; one that is down never blanks the others. */
export default function RouterCard() {
  const [fleet, setFleet] = useState<Fleet | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let live = true;
    platformApi.get<Fleet>("/platform/territories/fleet").then((f) => live && setFleet(f)).catch(() => live && setFailed(true));
    return () => { live = false; };
  }, []);

  return (
    <div className={styles.card} data-testid="router-card">
      <h2 className={styles.regionTitle}>Global login router</h2>
      {failed || (fleet && !fleet.controlPlaneAvailable) ? (
        <span className={styles.muted}>Control Plane unavailable, regional status cannot be shown.</span>
      ) : !fleet ? (
        <span className={styles.muted}>Loading regional status…</span>
      ) : (
        <div className={styles.section}>
          {fleet.regions.map((c) => (
            <div key={c.cell} data-testid={`router-${c.cell}`}>
              <strong>{c.region ?? c.cell.toUpperCase()}</strong>{" "}
              {c.available && c.summary
                ? <span>available · {c.summary.facilities} of {c.summary.tenants} clinics live · SLO {c.summary.sloStatus} · queue {c.summary.queueLag.pending} pending, {c.summary.queueLag.dead} dead</span>
                : <span className={styles.muted}>unavailable</span>}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
