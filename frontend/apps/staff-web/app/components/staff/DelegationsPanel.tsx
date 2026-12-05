"use client";

// ADM-019: Invites & delegations tab, delegations half. The owner lends a role they may delegate (GET
// /roles/delegations/grantable) to a colleague for up to 30 days, and can revoke early. Rules live on the server.
import { useCallback, useEffect, useState } from "react";
import Dialog from "../ui/Dialog";
import StatusPill from "../ui/StatusPill";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { api, reasonText } from "../../lib/api";
import { delegationBody, delegationStatus, formIssue, maxUntil, toLocalInput, type Delegation, type DelegationForm, type GrantableRole } from "../../lib/delegation";
import styles from "../../(clinic)/staff/staff.module.css";
import type { Staff } from "../../(clinic)/staff/staffModel";

const TONE = { active: "ok", expired: "neutral", revoked: "danger" } as const;

export default function DelegationsPanel({ staff, canEdit }: { staff: Staff[]; canEdit: boolean }) {
  const [rows, setRows] = useState<Delegation[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const load = useCallback(async () => {
    setError(null);
    try { setRows(await api.get<Delegation[]>("/roles/delegations")); } catch (e) { setError(reasonText(e, "Couldn't load delegations. Try again.")); }
  }, []);
  useEffect(() => { void Promise.resolve().then(load); }, [load]);

  const nameOf = (id: string) => staff.find((s) => s.id === id)?.name ?? "Former staff member";

  async function revoke(d: Delegation) {
    setBusyId(d.id); setNotice(null);
    try { await api.delete(`/roles/delegations/${d.id}`); setNotice(`Revoked ${d.delegatedRoleName} for ${nameOf(d.staffId)}. It stops applying on their next request.`); await load(); }
    catch (e) { setNotice(reasonText(e, "Couldn't revoke. Try again.")); }
    finally { setBusyId(null); }
  }

  return (
    <div className={styles.card}>
      <div className={styles.header}>
        <h2 className={styles.title}>Delegations</h2>
        {canEdit && <button className={styles.inviteBtn} onClick={() => setOpen(true)}>New delegation</button>}
      </div>
      {notice && <div className={styles.formError} role="status">{notice}</div>}
      {error ? <ErrorState message={error} onRetry={load} /> : rows === null ? <Skeleton rows={3} label="Loading delegations" /> : rows.length === 0 ? (
        <EmptyState icon="users" title="No delegations." hint={canEdit ? "Use New delegation to let a colleague cover for you while you are away." : undefined} />
      ) : (
        <div className={styles.tableWrap}>
          <table className={styles.table} aria-label="Delegations">
            <thead><tr><th scope="col">Covering</th><th scope="col">Delegated</th><th scope="col">Until</th><th scope="col">Status</th><th scope="col"></th></tr></thead>
            <tbody>
              {rows.map((d) => {
                const st = delegationStatus(d);
                return (
                  <tr key={d.id}>
                    <td><span className={styles.staffName}>{nameOf(d.staffId)}</span><span className={styles.staffEmail}>{d.reason}</span></td>
                    <td>{d.delegatedRoleName}</td>
                    <td>{new Date(d.expiresAt).toLocaleString("en-GB", { dateStyle: "medium", timeStyle: "short" })}</td>
                    <td><StatusPill tone={TONE[st]} label={st[0].toUpperCase() + st.slice(1)} /></td>
                    <td>{canEdit && st === "active" && <button className={styles.actionBtn} disabled={busyId === d.id} onClick={() => revoke(d)}>Revoke</button>}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
      <p className={styles.note}>A delegation lasts 30 days at most and ends by itself. Actions taken under it are audited as delegated.</p>
      {open && canEdit && <NewDelegation staff={staff} onClose={() => setOpen(false)} onSaved={async () => { setOpen(false); setNotice("Delegation saved."); await load(); }} />}
    </div>
  );
}

function NewDelegation({ staff, onClose, onSaved }: { staff: Staff[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const [roles, setRoles] = useState<GrantableRole[] | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  const [f, setF] = useState<DelegationForm>({ staffId: "", roleId: "", until: "", reason: "" });
  const [saving, setSaving] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const now = new Date();

  useEffect(() => {
    api.get<GrantableRole[]>("/roles/delegations/grantable").then(setRoles, (e) => setLoadErr(reasonText(e, "Couldn't load what you can delegate.")));
  }, []);
  const picked = roles?.find((r) => r.id === f.roleId);

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    const issue = formIssue(f, new Date());
    if (issue) { setErr(issue); return; }
    setSaving(true); setErr(null);
    try { await api.post("/roles/delegations", delegationBody(f)); await onSaved(); }
    catch (x) { setErr(reasonText(x, "Couldn't save the delegation.")); setSaving(false); }
  }

  return (
    <Dialog title="New delegation" onClose={onClose}>
      {loadErr ? <div className={styles.formError} role="alert">{loadErr}</div> : roles === null ? <Skeleton rows={3} label="Loading" /> : roles.length === 0 ? (
        <EmptyState icon="shield" title="There is nothing you can delegate." />
      ) : (
        <form className={styles.dialogForm} onSubmit={submit}>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="dlgStaff">Covering colleague</label>
            <select id="dlgStaff" className={styles.select} value={f.staffId} onChange={(e) => setF({ ...f, staffId: e.target.value })} required>
              <option value="">Select a colleague…</option>
              {staff.filter((s) => s.status === "active").map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
            </select>
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="dlgRole">Delegate</label>
            <select id="dlgRole" className={styles.select} value={f.roleId} onChange={(e) => setF({ ...f, roleId: e.target.value })} required>
              <option value="">Select a role…</option>
              {roles.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}
            </select>
            {picked && <span className={styles.note}>{picked.permissions.join(", ") || "No permissions"}{picked.stepUpRequired ? " · asks you to confirm with a step-up" : ""}</span>}
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="dlgUntil">Until (30 days at most)</label>
            <input id="dlgUntil" type="datetime-local" className={styles.input} value={f.until} min={toLocalInput(now)} max={maxUntil(now)} onChange={(e) => setF({ ...f, until: e.target.value })} required />
          </div>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="dlgReason">Reason</label>
            <input id="dlgReason" className={styles.input} value={f.reason} onChange={(e) => setF({ ...f, reason: e.target.value })} required />
          </div>
          <button className={styles.submit} type="submit" disabled={saving}>{saving ? "Saving…" : "Delegate"}</button>
          {err && <div className={styles.formError} role="alert">{err}</div>}
        </form>
      )}
    </Dialog>
  );
}
