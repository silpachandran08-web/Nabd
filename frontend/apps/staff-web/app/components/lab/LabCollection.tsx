"use client";

// PHL-045: sample collection in three steps. 1 Patient identity (name and MRN from the order, two identifiers confirmed),
// 2 Fasting check (hours against the order's requirement, warning when short), 3 Tubes in order of draw (the server's proposal,
// one per container). Collect creates one accession per tube; each gets a label button (PDF with a Code 128 barcode).
import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { api, errorText, intentKeys } from "../../lib/api";
import { EmptyState, ErrorState, Skeleton } from "../ui/StateViews";
import { openPdf } from "../consult/LabTestsParts";
import {
  IDENTITY_METHODS, belowFasting, collectBody, hoursError, isConflict,
  type CollectedSample, type CollectionPlan, type IdentityMethod,
} from "../../lib/labCollection";
import styles from "../../(clinic)/setup/setup.module.css";
import lab from "./lab.module.css";

type Step = 1 | 2 | 3;

export default function LabCollection({ orderId }: { orderId: string }) {
  const t = useTranslations("shell.lab.collection");
  const tc = useTranslations("shell.lab.container");
  const tubeName = (c: string) => (tc.has(c) ? tc(c) : c);
  const [plan, setPlan] = useState<CollectionPlan | null>(null);
  const [loadError, setLoadError] = useState<{ text: string; conflict: boolean } | null>(null);
  const [step, setStep] = useState<Step>(1);
  const [method, setMethod] = useState<IdentityMethod>("name_dob");
  const [confirmed, setConfirmed] = useState(false);
  const [hours, setHours] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [samples, setSamples] = useState<CollectedSample[] | null>(null);
  const [labelFailed, setLabelFailed] = useState(false);
  const keys = useRef(intentKeys()); // a retry after a timeout re-sends the same key, so it cannot collect twice

  const load = useCallback(async () => {
    setPlan(null);
    setLoadError(null);
    try {
      setPlan(await api.get<CollectionPlan>(`/lab/orders/${orderId}/collection-plan`));
    } catch (e) {
      setLoadError({ text: errorText(e, t("loadFailed")), conflict: isConflict(e) });
    }
  }, [orderId, t]);
  // eslint-disable-next-line react-hooks/set-state-in-effect -- fetch on mount
  useEffect(() => { void load(); }, [load]);

  if (loadError) {
    return loadError.conflict
      ? <EmptyState title={t("alreadyDone")} hint={loadError.text} />
      : <ErrorState message={loadError.text} onRetry={() => void load()} retryLabel={t("retry")} />;
  }
  if (!plan) return <Skeleton rows={4} label={t("loading")} />;

  const hErr = hoursError(plan, hours);
  const short = belowFasting(plan, hours);

  async function collect(p: CollectionPlan) {
    setBusy(true);
    setError(null);
    const body = collectBody(p, method, hours, new Date());
    try {
      const r = await api.post<{ samples: CollectedSample[] }>(`/lab/orders/${orderId}/collections`, body, { idempotencyKey: keys.current.get("collect", body) });
      keys.current.done("collect");
      setSamples(r.samples);
    } catch (e) {
      setError(errorText(e, t("failed")));
    } finally {
      setBusy(false);
    }
  }

  async function label(accession: string) {
    setLabelFailed(false);
    if (!(await openPdf(() => api.get<Blob>(`/lab/samples/${encodeURIComponent(accession)}/label`, { as: "blob" })))) setLabelFailed(true);
  }

  if (samples) {
    return (
      <div className={styles.card}>
        <h2>{t("doneTitle")}</h2>
        {labelFailed && <div className={styles.error} role="alert">{t("labelFailed")}</div>}
        <ul>
          {samples.map((s) => (
            <li key={s.sampleId}>
              <span>{tubeName(s.container)} </span>
              <strong>{s.accession}</strong>{" "}
              <button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => void label(s.accession)}>{t("printLabel")}</button>
            </li>
          ))}
        </ul>
      </div>
    );
  }

  return (
    <div className={styles.card}>
      <h2>{t("title")}</h2>
      {error && <div className={styles.error} role="alert">{error}</div>}

      {step === 1 && (
        <fieldset>
          <legend>{t("step1")}</legend>
          <p><strong>{plan.patientName}</strong>{plan.mrn ? ` (${plan.mrn})` : ""}</p>
          <p>{t("identityHint")}</p>
          {IDENTITY_METHODS.map((m) => (
            <label key={m} className={lab.target}>
              <input type="radio" name="method" value={m} checked={method === m} onChange={() => setMethod(m)} /> {t(`method.${m}`)}
            </label>
          ))}
          <label className={lab.target}>
            <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> {t("identityConfirmed")}
          </label>
          <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={!confirmed} onClick={() => setStep(2)}>{t("next")}</button>
        </fieldset>
      )}

      {step === 2 && (
        <fieldset>
          <legend>{t("step2")}</legend>
          <p>{plan.fastingRequiredHours ? t("fastingRequired", { hours: plan.fastingRequiredHours }) : t("fastingNone")}</p>
          <label>
            {t("fastingHours")}
            <input type="number" inputMode="numeric" min={0} max={24} value={hours} onChange={(e) => setHours(e.target.value)} aria-invalid={!!hErr} />
          </label>
          {hErr && <div role="alert">{t(`hoursError.${hErr}`)}</div>}
          {short && <div role="alert">{t("nonFastingWarning", { hours: plan.fastingRequiredHours ?? 0 })}</div>}
          <div>
            <button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => setStep(1)}>{t("back")}</button>
            <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={!!hErr} onClick={() => setStep(3)}>{t("next")}</button>
          </div>
        </fieldset>
      )}

      {step === 3 && (
        <fieldset>
          <legend>{t("step3")}</legend>
          {plan.containers.length === 0 ? <p>{t("noContainers")}</p> : (
            <ol>
              {plan.containers.map((c) => (
                <li key={c.container}>
                  <strong>{tubeName(c.container)}</strong>
                  {c.drawSequence == null && <em> {t("noDrawOrder")}</em>}
                  <ul>{c.items.map((i) => <li key={i.itemId}>{i.code} {i.name}</li>)}</ul>
                </li>
              ))}
            </ol>
          )}
          <p>{t("drawOrderReview")}</p>
          <div>
            <button type="button" className={`${styles.btn} ${lab.target}`} onClick={() => setStep(2)}>{t("back")}</button>
            <button type="button" className={`${styles.btnPrimary} ${lab.target}`} disabled={busy || plan.containers.length === 0} onClick={() => void collect(plan)}>
              {busy ? t("collecting") : t("collect")}
            </button>
          </div>
        </fieldset>
      )}
    </div>
  );
}
