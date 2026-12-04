"use client";

// PHL-049: the doctor's lab results inbox (doctor.results): validated reports of your own orders, critical and new first, with the PDF,
// "seen" and release to the patient. A lab:release holder also gets the held-back list. The server enforces who sees and releases what.
// shortcut: plain English strings like the other lab screens, move to shell.json messages with their i18n pass
import { useCallback, useEffect, useState } from "react";
import styles from "../../(clinic)/setup/setup.module.css";
import lab from "./lab.module.css";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, errorText, reasonText } from "../../lib/api";
import { getPermissions } from "../../lib/session";
import { formatClinicDate } from "../../lib/clinicTime";
import { canRelease, patientState, sortInbox, type Inbox, type ReportItem } from "../../lib/labReports";

type View = "inbox" | "held";

export default function LabReportInbox() {
  const perms = getPermissions();
  const canView = perms.includes("lab:view");
  const canHeld = perms.includes("lab:release");
  const [view, setView] = useState<View>("inbox");
  const [items, setItems] = useState<ReportItem[] | null>(null);
  const [unread, setUnread] = useState(0);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [notice, setNotice] = useState<{ text: string; error: boolean } | null>(null);

  const load = useCallback(async (v: View) => {
    setLoading(true);
    setLoadError(null);
    try {
      if (v === "inbox") {
        const r = await api.get<Inbox>("/lab/reports/inbox");
        setItems(sortInbox(r.items));
        setUnread(r.unread);
      } else {
        setItems(sortInbox(await api.get<ReportItem[]>("/lab/reports/withheld")));
      }
    } catch (e) {
      setItems(null);
      setLoadError(errorText(e, "Couldn't load the lab reports."));
    } finally { setLoading(false); }
  }, []);
  useEffect(() => { if (canView) void Promise.resolve().then(() => load(view)); }, [canView, view, load]);

  if (!canView) return <main><EmptyState icon="shield" title="You don't have access to lab results." /></main>;

  const act = async (r: ReportItem, what: () => Promise<string | null>) => {
    setBusy(r.id);
    setNotice(null);
    try {
      const text = await what();
      if (text) setNotice({ text, error: false });
      await load(view);
    } catch (e) {
      setNotice({ text: reasonText(e, "That didn't work. Nothing was changed."), error: true });
    } finally { setBusy(null); }
  };

  const open = (r: ReportItem) => act(r, async () => {
    const pdf = await api.get<Blob>(`/lab/reports/${r.id}/pdf`, { as: "blob" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(pdf);
    a.download = `lab-report-v${r.version}.pdf`;
    a.click();
    URL.revokeObjectURL(a.href);
    if (!r.acknowledged && view === "inbox") await api.post(`/lab/reports/${r.id}/ack`, {}); // opening it counts as seen
    return null;
  });
  const seen = (r: ReportItem) => act(r, async () => { await api.post(`/lab/reports/${r.id}/ack`, {}); return null; });
  const release = (r: ReportItem) => act(r, async () => {
    const out = await api.post<{ status?: string; notice?: string | null; error?: string | null }>(`/lab/reports/${r.id}/release`, {});
    return out.error ? `Released, but: ${out.error}` : "Released to the patient: they get a secure link by message.";
  });

  return (
    <main>
      <h1>Lab results{view === "inbox" && unread > 0 ? ` (${unread} new)` : ""}</h1>
      {canHeld && (
        <div className={lab.tabs} role="tablist" aria-label="Lab reports">
          {(["inbox", "held"] as const).map((v) => (
            <button key={v} type="button" role="tab" aria-selected={view === v} className={view === v ? lab.tabOn : lab.tab} onClick={() => { setView(v); setNotice(null); }}>
              {v === "inbox" ? "My results" : "Held back from patients"}
            </button>
          ))}
        </div>
      )}
      {notice && <p className={notice.error ? `${lab.notice} ${lab.noticeError}` : lab.notice} role={notice.error ? "alert" : "status"}>{notice.text}</p>}

      {loading ? <Skeleton rows={6} label="Loading" />
        : loadError ? <ErrorState message={loadError} onRetry={() => void load(view)} retryLabel="Retry" />
        : !items?.length ? <EmptyState icon="info" title={view === "inbox" ? "No lab results yet." : "No reports are held back."} />
        : (
          <div className={styles.tableWrap}>
            <table className={styles.table}>
              <thead><tr>
                <th scope="col">Patient</th><th scope="col">Report</th><th scope="col">With the patient</th><th scope="col">Date</th>
                <th scope="col"><span className="sr-only">Actions</span></th>
              </tr></thead>
              <tbody>
                {items.map((r) => (
                  <tr key={r.id} data-unread={!r.acknowledged}>
                    <td><bdi>{r.patientName}</bdi></td>
                    <td>
                      {!r.acknowledged && <strong>New </strong>}
                      Version {r.version}
                      {r.updated && <div className={lab.delta}>Updated report</div>}
                      {r.critical && <div><span className={`${lab.flag} ${lab.flagC}`}>Critical</span></div>}
                      {r.sensitive && <div className={lab.sub}>Sensitive</div>}
                    </td>
                    <td>{patientState(r)}</td>
                    <td dir="ltr">{formatClinicDate(r.createdAt)}</td>
                    <td>
                      <button type="button" className={`${styles.btn} ${lab.target}`} disabled={busy === r.id} onClick={() => void open(r)}>Open PDF</button>
                      {view === "inbox" && !r.acknowledged && (
                        <button type="button" className={`${styles.btn} ${lab.target}`} disabled={busy === r.id} onClick={() => void seen(r)}>Mark seen</button>
                      )}
                      {canRelease(r, perms) && (
                        <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={busy === r.id} onClick={() => void release(r)}>Release to patient</button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
    </main>
  );
}
