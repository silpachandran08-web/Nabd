"use client";

// CLN-033: the CSO's alert tier switch. POST /internal/v1/clinical/alert-tiers/{region}/versions (kb_import:edit, super_admin).
// The form starts from the tiers shipped as version 1; a pair left unchanged keeps its shipped tier on the server anyway.
// Absent, not disabled, for an operator without kb_import:edit.
import { useState } from "react";
import styles from "../fleet/fleet.module.css";
import { platformApi, platformError, useOperatorAccess } from "../platformApi";
import RoleDenied from "../../../components/platform/RoleDenied";
import { Skeleton } from "../../../components/ui/StateViews";

export const TIERS = ["interruptive", "required_decision", "advisory"] as const;
export const REGIONS = ["IN", "SA", "AE", "QA"] as const;
export const SHIPPED: { kind: string; severity: string; tier: string }[] = [
  ["allergy", "severe", "interruptive"], ["allergy", "moderate", "advisory"], ["allergy", "mild", "advisory"],
  ["pregnancy", "severe", "interruptive"], ["pregnancy", "caution", "required_decision"], ["controlled", "caution", "required_decision"],
  ["ddi", "contraindicated", "interruptive"], ["ddi", "major", "interruptive"], ["ddi", "moderate", "advisory"], ["ddi", "minor", "advisory"],
  ["duplicate", "contraindicated", "required_decision"], ["duplicate", "major", "required_decision"], ["duplicate", "moderate", "advisory"], ["duplicate", "minor", "advisory"],
].map(([kind, severity, tier]) => ({ kind, severity, tier }));

// The operator token is a /v1 client; the CSO endpoints live under /internal/v1 on the same host.
const path = (region: string) => `/../internal/v1/clinical/alert-tiers/${region}/versions`;

export default function AlertTiersPage() {
  const access = useOperatorAccess();
  const [region, setRegion] = useState<string>("IN");
  const [rows, setRows] = useState(SHIPPED);
  const [ack, setAck] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState<string | null>(null);

  if (!access.ready) return <main className={styles.page}><Skeleton rows={4} label="Loading" /></main>;
  const allowed = !!access.profile?.permissions.includes("kb_import:edit");

  async function save() {
    setBusy(true); setError(null); setDone(null);
    try {
      const r = await platformApi.post<{ version: number }>(path(region), { csoAckRef: ack.trim(), tiers: rows });
      setDone(`Version ${r.version} is now active for ${region}.`);
    } catch (e) { setError(platformError(e, "Couldn't switch the alert tiers. Try again.")); }
    finally { setBusy(false); }
  }

  return (
    <main className={styles.page}>
      <div className={styles.header}>
        <div><h1 className={styles.title}>Alert tiers</h1><p className={styles.subtitle}>How each Rx warning is shown to doctors in a region. New warnings follow the active version; stored decisions stay valid.</p></div>
      </div>
      {!allowed ? <RoleDenied surface="Alert tiers" /> : (
        <form onSubmit={(e) => { e.preventDefault(); void save(); }} data-testid="alert-tier-form">
          <label htmlFor="at-region" style={{ display: "block", fontSize: 12 }}>Region</label>
          <select id="at-region" value={region} onChange={(e) => setRegion(e.target.value)} style={{ minBlockSize: 44, marginBlockEnd: 12 }}>
            {REGIONS.map((r) => <option key={r} value={r}>{r}</option>)}
          </select>
          <div style={{ overflowInline: "auto" } as React.CSSProperties}>
            <table style={{ inlineSize: "100%" }}>
              <thead><tr><th scope="col">Warning</th><th scope="col">Severity</th><th scope="col">Shown as</th></tr></thead>
              <tbody>{rows.map((r, i) => (
                <tr key={`${r.kind}:${r.severity}`}>
                  <td>{r.kind}</td><td>{r.severity}</td>
                  <td>
                    <select aria-label={`${r.kind} ${r.severity}`} value={r.tier} style={{ minBlockSize: 44 }}
                      onChange={(e) => setRows((prev) => prev.map((x, j) => (j === i ? { ...x, tier: e.target.value } : x)))}>
                      {TIERS.map((t) => <option key={t} value={t}>{t.replace("_", " ")}</option>)}
                    </select>
                  </td>
                </tr>
              ))}</tbody>
            </table>
          </div>
          <label htmlFor="at-ack" style={{ display: "block", fontSize: 12, marginBlockStart: 12 }}>CSO approval reference (required)</label>
          <input id="at-ack" value={ack} maxLength={200} onChange={(e) => setAck(e.target.value)} style={{ minBlockSize: 44, inlineSize: "100%", maxInlineSize: 420 }} />
          {error && <p role="alert" data-testid="alert-tier-error">{error}</p>}
          {done && <p role="status" data-testid="alert-tier-done">{done}</p>}
          <button type="submit" disabled={busy || ack.trim() === ""} style={{ minBlockSize: 44, marginBlockStart: 12 }}>{busy ? "Switching" : "Activate new version"}</button>
        </form>
      )}
    </main>
  );
}
