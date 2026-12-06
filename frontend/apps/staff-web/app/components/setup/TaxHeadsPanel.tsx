"use client";

// FIN-009: set a charge head's tax class, SAC/HSN and rate through the guided picker (GET /billing/tax/guided-picker,
// PATCH /setup/charges/{id}/tax) and see the effect on one unit at its base price. Editing needs setup:edit and is absent without it.
import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { formatMoney } from "@nabd/domain";
import styles from "../../(clinic)/setup/setup.module.css";
import { ErrorState, Skeleton } from "../ui/StateViews";
import { can } from "../../lib/permissions";
import { getIdentity } from "../../lib/session";
import { api, intentKeys, reasonText } from "../../lib/api";
import { rateError, sacError, step, taxBody, type Picker, type PickerOutcome, type TaxHead } from "../../lib/taxPicker";

type Charge = { id: string; name: string; category: string };

export default function TaxHeadsPanel({ charges }: { charges: Charge[] }) {
  const t = useTranslations("billing.taxSetup");
  const edit = can("setup:edit");
  const jurisdiction = getIdentity()?.tenantRegion ?? "";
  const [picker, setPicker] = useState<Picker | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [chargeId, setChargeId] = useState(charges[0]?.id ?? "");
  const [qid, setQid] = useState<string | null>(null);
  const [outcome, setOutcome] = useState<PickerOutcome | null>(null);
  const [sac, setSac] = useState("");
  const [rate, setRate] = useState("");
  const [inclusive, setInclusive] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState<TaxHead | null>(null);
  const keys = useRef(intentKeys());

  async function load() {
    setLoadError(null); setPicker(null);
    try {
      const p = await api.get<Picker>(`/billing/tax/guided-picker?jurisdiction=${encodeURIComponent(jurisdiction)}`);
      setPicker(p); setQid(p.questions[0]?.id ?? null);
    } catch (e) { setLoadError(reasonText(e, t("loadFailed"))); }
  }
  // eslint-disable-next-line react-hooks/set-state-in-effect -- initial load; state is set after the awaited fetch
  useEffect(() => { void load(); }, []);

  function answer(i: number) {
    if (!picker || !qid) return;
    const next = step(picker, qid, i);
    if (!next) return;
    setSaved(null); setError(null);
    if ("question" in next) { setQid(next.question.id); return; }
    setOutcome(next.outcome); setQid(null);
    setRate(next.outcome.gstRate ? String(next.outcome.gstRate) : "");
  }
  function restart() { setOutcome(null); setSaved(null); setError(null); setQid(picker?.questions[0]?.id ?? null); }

  const badSac = sacError(sac);
  const badRate = outcome ? rateError(outcome.taxCategory, rate) : false;

  async function save() {
    if (!outcome || badSac || badRate || busy) return;
    const body = taxBody(outcome.taxCategory, sac, rate, inclusive);
    setBusy(true); setError(null);
    try {
      setSaved(await api.patch<TaxHead>(`/setup/charges/${chargeId}/tax`, body, { idempotencyKey: keys.current.get(`tax:${chargeId}`, body) }));
      keys.current.done(`tax:${chargeId}`);
    } catch (e) { setError(reasonText(e, t("saveFailed"))); }
    setBusy(false);
  }

  const question = picker?.questions.find((q) => q.id === qid);
  return (
    <div className={styles.card}>
      <h2 className={styles.cardTitle}>{t("title")}</h2>
      <p className={styles.hint}>{t("hint")}</p>
      {loadError ? <ErrorState message={loadError} onRetry={() => void load()} /> : !picker ? <Skeleton rows={3} label={t("loading")} />
        : picker.questions.length === 0 ? <p className={styles.hint}>{t("noPicker")}</p>
        : charges.length === 0 ? <p className={styles.hint}>{t("noCharges")}</p> : (
        <>
          <div className={styles.field}>
            <label className={styles.label} htmlFor="tax-charge">{t("charge")}</label>
            <select id="tax-charge" className={styles.select} value={chargeId} onChange={(e) => { setChargeId(e.target.value); restart(); }}>
              {charges.map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
            </select>
          </div>
          {question && (
            <div role="group" aria-label={question.text}>
              <p className={styles.label}>{question.text}</p>
              <div className={styles.actions}>
                {question.answers.map((a, i) => <button key={a.label} className={styles.btn} style={{ minBlockSize: 44 }} onClick={() => answer(i)}>{a.label}</button>)}
              </div>
            </div>
          )}
          {outcome && (
            <div>
              <p className={styles.hint} data-testid="tax-outcome">{t(`class.${outcome.taxCategory}`)}{outcome.gstRate ? ` · ${outcome.gstRate}%` : ""}. {outcome.note}</p>
              <div className={styles.field}>
                <label className={styles.label} htmlFor="tax-sac">{t("sacHsn")}</label>
                <input id="tax-sac" className={styles.input} inputMode="numeric" value={sac} readOnly={!edit} onChange={(e) => setSac(e.target.value)} aria-invalid={sac !== "" && badSac} />
                {sac !== "" && badSac && <div role="alert" className={styles.hint}>{t("sacError")}</div>}
              </div>
              {outcome.taxCategory === "taxable" && (
                <div className={styles.field}>
                  <label className={styles.label} htmlFor="tax-rate">{t("rate")}</label>
                  <input id="tax-rate" className={styles.input} inputMode="decimal" value={rate} readOnly={!edit} onChange={(e) => setRate(e.target.value)} aria-invalid={rate !== "" && badRate} />
                </div>
              )}
              <label className={styles.label}><input type="checkbox" checked={inclusive} disabled={!edit} onChange={(e) => setInclusive(e.target.checked)} /> {t("inclusive")}</label>
              <div className={styles.actions}>
                {edit && <button className={styles.btnPrimary} style={{ minBlockSize: 44 }} disabled={busy || badSac || badRate} onClick={() => void save()}>{busy ? t("saving") : t("save")}</button>}
                <button className={styles.btn} style={{ minBlockSize: 44 }} onClick={restart}>{t("startOver")}</button>
              </div>
            </div>
          )}
          {error && <div role="alert" className={styles.hint}>{error}</div>}
          {saved && (
            <div role="status" data-testid="tax-preview">
              <p className={styles.label}>{t("saved")}</p>
              <p className={styles.hint}>{t("preview", { base: formatMoney(saved.preview.baseMinor, undefined, { minor: true }), tax: formatMoney(saved.preview.taxMinor, undefined, { minor: true }) })}</p>
              {saved.preview.taxes.map((x) => <p key={x.type} className={styles.hint}>{x.type} {x.rate}%: {formatMoney(x.amountMinor, undefined, { minor: true })}</p>)}
            </div>
          )}
          <p className={styles.hint}>{t("billOfSupply")}</p>
        </>
      )}
    </div>
  );
}
