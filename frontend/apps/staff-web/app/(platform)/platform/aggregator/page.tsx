"use client";

import { useCallback, useEffect, useState } from "react";
import styles from "./aggregator.module.css";
import { EmptyState, ErrorState, Skeleton } from "../../../components/ui/StateViews";
import RoleDenied from "../../../components/platform/RoleDenied";
import { isForbidden, platformApi, platformError } from "../platformApi";

// Matches GET /v1/platform/aggregator/demand (AggregatorDemandController, ACC-054). Aggregates only: a geohash-5 area (about 5 km), a specialty,
// counts. No phone, name or position finer than the area ever reaches this screen.
type Row = { area: string; specialty: string; searches: number; unmatched: number; listedClinics: number };
type Report = { region: string | null; from: string; to: string; edgeAvailable: boolean; rows: Row[] };

const isoDay = (offset: number) => new Date(Date.now() + offset * 86_400_000).toISOString().slice(0, 10);
const areaLabel = (a: string) => (a === "none" ? "No position sent" : a);
const specialtyLabel = (s: string) => (s === "any" ? "Any specialty" : s);

export default function AggregatorDemandPage() {
  const [from, setFrom] = useState(isoDay(-1));
  const [to, setTo] = useState(isoDay(-1));
  const [report, setReport] = useState<Report | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [forbidden, setForbidden] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setReport(await platformApi.get<Report>(`/platform/aggregator/demand?from=${from}&to=${to}`));
    } catch (e) {
      if (isForbidden(e)) setForbidden(true);
      else setError(platformError(e, "Couldn't load the demand report. Try again."));
    } finally {
      setLoading(false);
    }
  }, [from, to]);

  useEffect(() => {
    void Promise.resolve().then(load);
  }, [load]);

  return (
    <main className={styles.page}>
      <div className={styles.header}>
        <h1 className={styles.title}>Aggregator demand vs coverage</h1>
        <p className={styles.subtitle}>
          Searches and unmatched searches by area and specialty, next to the listed clinics that cover them. Areas are 5 km cells; the report holds no patient data.
        </p>
      </div>

      {forbidden ? (
        <RoleDenied surface="Aggregator demand" />
      ) : (
        <>
          <div className={styles.filters}>
            <label className={styles.field}>
              <span>From</span>
              <input type="date" value={from} max={to} onChange={(e) => e.target.value && setFrom(e.target.value)} />
            </label>
            <label className={styles.field}>
              <span>To</span>
              <input type="date" value={to} min={from} onChange={(e) => e.target.value && setTo(e.target.value)} />
            </label>
          </div>

          {loading ? (
            <Skeleton rows={6} label="Loading demand report" />
          ) : error ? (
            <ErrorState message={error} onRetry={load} />
          ) : !report || !report.edgeAvailable ? (
            <ErrorState message="The search service for this region is not reachable right now. Try again shortly." onRetry={load} />
          ) : report.rows.length === 0 ? (
            <EmptyState icon="chart" title="No searches in this period" hint="The previous day's report is ready early each morning." />
          ) : (
            <div className={styles.tableWrap}>
              <table className={styles.table} data-testid="demand-table">
                <thead>
                  <tr>
                    <th scope="col">Area</th>
                    <th scope="col">Specialty</th>
                    <th scope="col" className={styles.num}>Searches</th>
                    <th scope="col" className={styles.num}>Unmatched</th>
                    <th scope="col" className={styles.num}>Listed clinics</th>
                    <th scope="col">Coverage</th>
                  </tr>
                </thead>
                <tbody>
                  {report.rows.map((r) => (
                    <tr key={`${r.area}|${r.specialty}`}>
                      <td className={styles.mono}>{areaLabel(r.area)}</td>
                      <td>{specialtyLabel(r.specialty)}</td>
                      <td className={styles.num}>{r.searches}</td>
                      <td className={styles.num}>{r.unmatched}</td>
                      <td className={styles.num}>{r.listedClinics}</td>
                      <td>
                        {r.listedClinics === 0 && r.unmatched > 0 ? (
                          <span className={styles.gap}>No clinic listed</span>
                        ) : (
                          <span className={styles.muted}>Covered</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
    </main>
  );
}
