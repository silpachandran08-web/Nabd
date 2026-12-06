"use client";

// FIN-029: move a sold package: give the remaining sessions to a linked family member (OTP from the holder), or change
// to another package with the unused sessions credited. Each panel is absent unless the role holds its permission.
import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import styles from "./packages.module.css";
import { api, ApiError } from "../../lib/api";
import type { InstanceT, PackageT } from "./packagesModel";
import { money } from "./packagesModel";

type Member = { patientId: string; name: string; relation: string };
type Preview = { targetPackageName: string; creditMinor: number; newPriceMinor: number; payableMinor: number; refundMinor: number };
type Changed = { newInstanceId: string; payableMinor?: number | null; refundMinor?: number | null };

const minor = (n: number) => money(n / 100);

export default function InstanceMove({ instance, packages, canTransfer, canChange, onDone }: {
  instance: InstanceT; packages: PackageT[]; canTransfer: boolean; canChange: boolean; onDone: () => void;
}) {
  const live = instance.status === "active" || instance.status === "grace";
  if (!live || (!canTransfer && !canChange)) return null;
  return (
    <div className={styles.row}>
      {canTransfer && <TransferPanel instance={instance} onDone={onDone} />}
      {canChange && <ChangePanel instance={instance} packages={packages} onDone={onDone} />}
    </div>
  );
}

function TransferPanel({ instance, onDone }: { instance: InstanceT; onDone: () => void }) {
  const t = useTranslations("billing.packageMove");
  const [members, setMembers] = useState<Member[] | null>(null);
  const [loadFailed, setLoadFailed] = useState(false);
  const [recipient, setRecipient] = useState("");
  const [sent, setSent] = useState<{ transferId: string; otpSentTo: string } | null>(null);
  const [otp, setOtp] = useState("");
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [done, setDone] = useState(false);

  useEffect(() => {
    let off = false;
    api.get<Member[]>(`/packages/instances/${instance.id}/transfer-candidates`)
      .then((m) => { if (!off) setMembers(m); }).catch(() => { if (!off) setLoadFailed(true); });
    return () => { off = true; };
  }, [instance.id]);

  const reason = (e: unknown) => {
    if (e instanceof ApiError && e.code === "TRANSFER_LIMIT") return t("limit");
    if (e instanceof ApiError && e.code === "NOT_FAMILY_LINKED") return t("notFamily");
    if (e instanceof ApiError && e.code === "OTP_INVALID") return t("otpInvalid");
    if (e instanceof ApiError && e.code === "OTP_EXPIRED") return t("otpExpired");
    return e instanceof ApiError && e.detail ? e.detail : t("failed");
  };

  async function request() {
    setBusy(true); setMsg(null);
    try { setSent(await api.post(`/packages/instances/${instance.id}/transfers`, { recipientPatientId: recipient })); }
    catch (e) { setMsg(reason(e)); } finally { setBusy(false); }
  }
  async function confirm() {
    if (!sent) return;
    setBusy(true); setMsg(null);
    try { // keepSession: a wrong code is the answer, not an expired login
      await api.post(`/packages/transfers/${sent.transferId}/confirm`, { otp }, { keepSession: true });
      setDone(true); onDone();
    } catch (e) {
      setMsg(reason(e));
      if (e instanceof ApiError && e.code === "OTP_EXPIRED") { setSent(null); setOtp(""); }
    } finally { setBusy(false); }
  }

  return (
    <div className={`${styles.card} ${styles.cardFlush}`}>
      <h2 className={styles.cardTitle}>{t("transferTitle")}</h2>
      {done ? <p role="status">{t("transferred")}</p>
        : loadFailed ? <div className={styles.bannerWarn} role="alert">{t("loadFailed")}</div>
        : members === null ? <p className={styles.muted}>{t("loading")}</p>
        : members.length === 0 ? <p className={styles.muted}>{t("noFamily")}</p>
        : !sent ? (
          <>
            <div className={styles.field}>
              <label htmlFor={`mv-r-${instance.id}`} className={styles.label}>{t("recipient")}</label>
              <select id={`mv-r-${instance.id}`} className={styles.input} value={recipient} onChange={(e) => setRecipient(e.target.value)}>
                <option value="">{t("choose")}</option>
                {members.map((m) => <option key={m.patientId} value={m.patientId}>{m.name} ({m.relation})</option>)}
              </select>
            </div>
            <button className={styles.btn} disabled={!recipient || busy} onClick={request}>{t("sendCode")}</button>
          </>
        ) : (
          <>
            <p className={styles.muted}>{t("codeSent", { phone: sent.otpSentTo })}</p>
            <div className={styles.field}>
              <label htmlFor={`mv-o-${instance.id}`} className={styles.label}>{t("code")}</label>
              <input id={`mv-o-${instance.id}`} className={styles.input} inputMode="numeric" autoComplete="one-time-code" maxLength={6}
                value={otp} onChange={(e) => setOtp(e.target.value.replace(/\D/g, ""))} />
            </div>
            <button className={styles.btn} disabled={otp.length !== 6 || busy} onClick={confirm}>{t("confirm")}</button>
          </>
        )}
      {msg && <div className={styles.bannerWarn} role="alert">{msg}</div>}
    </div>
  );
}

function ChangePanel({ instance, packages, onDone }: { instance: InstanceT; packages: PackageT[]; onDone: () => void }) {
  const t = useTranslations("billing.packageMove");
  const options = packages.filter((p) => p.status === "on_sale" && p.id !== instance.packageId);
  const [target, setTarget] = useState("");
  const [preview, setPreview] = useState<Preview | null>(null);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [result, setResult] = useState<Changed | null>(null);

  async function pick(id: string) {
    setTarget(id); setPreview(null); setMsg(null);
    if (!id) return;
    setBusy(true);
    try { setPreview(await api.get<Preview>(`/packages/instances/${instance.id}/change-preview?targetPackageId=${id}`)); }
    catch (e) { setMsg(e instanceof ApiError && e.detail ? e.detail : t("failed")); } finally { setBusy(false); }
  }
  async function change() {
    setBusy(true); setMsg(null);
    try { setResult(await api.post<Changed>(`/packages/instances/${instance.id}/change`, { targetPackageId: target })); onDone(); }
    catch (e) { setMsg(e instanceof ApiError && e.detail ? e.detail : t("failed")); } finally { setBusy(false); }
  }

  return (
    <div className={`${styles.card} ${styles.cardFlush}`}>
      <h2 className={styles.cardTitle}>{t("changeTitle")}</h2>
      {result ? (
        <p role="status">{result.refundMinor ? t("changedRefund", { amount: minor(result.refundMinor) }) : t("changedDue", { amount: minor(result.payableMinor ?? 0) })}</p>
      ) : options.length === 0 ? <p className={styles.muted}>{t("noTargets")}</p> : (
        <>
          <div className={styles.field}>
            <label htmlFor={`mv-t-${instance.id}`} className={styles.label}>{t("target")}</label>
            <select id={`mv-t-${instance.id}`} className={styles.input} value={target} onChange={(e) => void pick(e.target.value)}>
              <option value="">{t("choose")}</option>
              {options.map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
            </select>
          </div>
          {preview && (
            <>
              <div className={styles.itemLine}><span>{t("credit")}</span><span>{minor(preview.creditMinor)}</span></div>
              <div className={styles.itemLine}><span>{t("newPrice")}</span><span>{minor(preview.newPriceMinor)}</span></div>
              {preview.refundMinor > 0
                ? <div className={styles.itemLine}><strong>{t("refund")}</strong><strong>{minor(preview.refundMinor)}</strong></div>
                : <div className={styles.itemLine}><strong>{t("payable")}</strong><strong>{minor(preview.payableMinor)}</strong></div>}
              <button className={styles.btn} disabled={busy} onClick={change}>{t("changeNow")}</button>
            </>
          )}
        </>
      )}
      {msg && <div className={styles.bannerWarn} role="alert">{msg}</div>}
    </div>
  );
}
