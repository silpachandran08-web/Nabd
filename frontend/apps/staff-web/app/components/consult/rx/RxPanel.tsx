"use client";

// FEF-030: the prescription card of the Plan step (pad, warnings, favourites, dose calculator, previous medicines)
// and its two dialogs (sign confirmation, warning decision). Mounted inside a PanelBoundary: a failure here
// leaves the note editor working.
import { useTranslations } from "next-intl";
import Link from "next/link";
import Dialog from "../../ui/Dialog";
import Icon from "../../ui/Icon";
import StatusPill from "../../ui/StatusPill";
import { can } from "../../../lib/permissions";
import { getIdentity } from "../../../lib/session";
import { age, type AuthedFetch, type PatientDetail, type Row, type RxWarning as Warning, type TeleModality } from "../shared";
import type { ClinicalContext } from "../clinical";
import DoseCalculator from "../DoseCalculator";
import FavouriteRxSetsPanel from "../FavouriteRxSetsPanel";
import { useRxSets } from "../../../lib/useRxSets";
import RxQuickActions from "./RxQuickActions";
import MedicinesList from "../MedicinesList";
import RxPad from "../RxPad";
import RxWarnings, { OverrideDialog, WARNING_TITLE_ID } from "../RxWarnings";
import RxInteractionWarnings from "../RxInteractionWarnings";
import InterruptiveAlert from "./InterruptiveAlert";
import { nextInterruptive } from "./alertTier";
import { rxItemLine } from "../shared";
import { hardStopCount, openWarningCount } from "./rxLogic";
import type { RxPad as Pad } from "./useRxPad";
import type { RxSigning } from "./useRxSigning";
import styles from "../consult.module.css";
import p from "../consultParts.module.css";

type Props = {
  entry: Row; patient: PatientDetail | null; authedFetch: AuthedFetch; ctx: ClinicalContext; reloadCtx: () => void;
  pad: Pad; signing: RxSigning; mayDecideRx: boolean; signBlocked: string | null; rxSource: string | null | undefined; drugKb: string | null | undefined;
};

export default function RxPanel({ entry, patient, authedFetch, ctx, reloadCtx, pad, signing, mayDecideRx, signBlocked, rxSource, drugKb }: Props) {
  const tx = useTranslations("consult.rxPanel");
  const g = useTranslations("glossary");
  const { rxItems, rxStatus, rxSaving, rxError, rxDirty } = pad;
  const signed = rxStatus === "signed";
  const openWarnings = openWarningCount(rxItems);
  const hardStops = hardStopCount(rxItems); // CLN-060
  const rxSets = useRxSets(authedFetch);
  // Advisory warnings (moderate/mild allergy) don't block but are acknowledged at signing; decisions already recorded are shown, not re-asked.
  const advisoryItems = rxItems.filter((i) => (i.warnings ?? []).some((w) => !w.requiresDecision && w.tier !== "hard_stop"));
  const focusDrug = (index: number) => {
    const el = document.getElementById(`rx-drug-${index}`) as HTMLInputElement | null;
    el?.focus();
    el?.select();
  };
  // CLN-033: only a warning the server tiered interruptive opens the modal, and only for someone who can decide; the rest stay inline.
  const interrupt = !signed && mayDecideRx && !signing.override && !rxDirty ? nextInterruptive(rxItems, signing.dismissed) : null;
  const pick = mayDecideRx && !signed ? (index: number, w: Warning, code: string) => void signing.pickReason(index, w, code) : undefined;
  return (
    <>
      <div className={`${styles.card} ${styles.cardPad24}`}>
        <div className={styles.rxHeader}>
          <h3 className={styles.rxTitle}>{g("rx.prescription")}{" "}{signed && <StatusPill tone="ok" label={tx("signed")} />}</h3>
          {signed && can("clinical:view") && (
            <div className={styles.rxHeaderActions}>
              <Link className={`${styles.backBtn} ${styles.anchorBtn}`} href={`/consult/rx/${entry.id}/print`}>{tx("printPrescription")}</Link>
            </div>
          )}
          {!signed && (
            <div className={styles.rxHeaderActions}>
              <button className={styles.backBtn} onClick={() => void pad.saveRx()} disabled={rxSaving}>{rxSaving ? tx("saving") : tx("save")}</button>
              {mayDecideRx && (
                <button className={`${styles.completeBtn} ${styles.hidePhone}`} onClick={signing.reviewAndSign} disabled={rxSaving}>{tx("reviewAndSign")}</button>
              )}
            </div>
          )}
        </div>
        {!signed && can("clinical:edit") && (
          <RxQuickActions entryId={entry.id} prescriptions={ctx.prescriptions} sets={rxSets.sets}
            filledCount={rxItems.filter((i) => i.drugName.trim() !== "").length}
            onApplied={(rx) => { pad.applySaved(rx); pad.setRxError(null); }} onError={pad.setRxError} onSetUsed={() => void rxSets.reload()} />
        )}
        {!signed && signBlocked && <p className={p.muted} role="status" data-testid="rx-sign-blocked">{tx(`signBlock.${signBlocked}`)}</p>}
        {!signed && <p className={p.muted}>{tx("theAllergyCheckMatchesDrug")}</p>}
        {rxError && <div className={styles.errorState} role="alert">{rxError}</div>}
        {openWarnings > 0 && !signed && (
          <div className={`${p.notice} ${p.noticeDanger} ${p.mbM}`} role="alert">
            <Icon name="alert" size={16} />
            <span>{tx("safetyWarning", { openWarnings })}{openWarnings === 1 ? "" : "s"} {" "}{tx("need")}{openWarnings === 1 ? "s" : ""} {" "}{tx("aDecisionBeforeThisPrescription")}</span>
          </div>
        )}
        {pad.teleRx && ( // CLN-060: how this teleconsult is held, and the consult type the server derived (never chosen here)
          <div className={p.row} data-testid="rx-tele-context">
            <StatusPill tone="info" label={tx(`teleConsultType.${pad.teleRx.consultType}`)} />
            {signed ? (
              <StatusPill tone="info" label={tx(`teleModality.${pad.teleRx.modality}`)} />
            ) : can("clinical:edit") ? (
              <label className={p.check}>
                <span className={p.muted}>{tx("teleModalityLabel")}</span>
                <select className={styles.select} value={pad.teleRx.modality} onChange={(e) => pad.chooseTeleModality(e.target.value as TeleModality)}>
                  {(["video", "audio", "text"] as const).map((m) => <option key={m} value={m}>{tx(`teleModality.${m}`)}</option>)}
                </select>
              </label>
            ) : <StatusPill tone="info" label={tx(`teleModality.${pad.teleRx.modality}`)} />}
          </div>
        )}
        {hardStops > 0 && !signed && (
          <div className={`${p.notice} ${p.noticeDanger} ${p.mbM}`} role="alert" data-testid="rx-tele-hard-stop-banner">
            <Icon name="alert" size={16} />
            <span>{tx("teleHardStops", { count: hardStops })}</span>
          </div>
        )}
        {rxItems.map((item, i) => (
          <div key={i}>
            <RxPad item={item} index={i} locked={signed} authedFetch={authedFetch} onChange={(patch) => pad.patchRxItem(i, patch)}>
              {!signed && rxItems.length > 1 && (
                <button type="button" className={styles.removeBtn} onClick={() => pad.removeRxItem(i)} aria-label={tx("remove")}>×</button>
              )}
            </RxPad>
            <RxWarnings
              item={item}
              locked={signed}
              onOverride={mayDecideRx ? (warning) => signing.askOverride(i, warning) : undefined}
              onChangeMedicine={() => focusDrug(i)}
              onRemove={rxItems.length > 1 ? () => pad.removeRxItem(i) : undefined}
              onPick={pick && ((w, code) => pick(i, w, code))} busy={signing.deciding}
              source={rxSource}
            />
            <RxInteractionWarnings item={item} locked={signed} onOverride={mayDecideRx ? (warning) => signing.askOverride(i, warning) : undefined} onChangeMedicine={() => focusDrug(i)} onRemove={rxItems.length > 1 ? () => pad.removeRxItem(i) : undefined} onPick={pick && ((w, code) => pick(i, w, code))} busy={signing.deciding} />
          </div>
        ))}
        {!signed && <button type="button" className={styles.backBtn} onClick={pad.addRxItem}>{tx("addDrug")}</button>}
        {/* CLN-009: the thumb-zone sign button (phone only). Never disabled by an open warning: tapping it saves, the server re-checks, and
            an unresolved severe allergy opens the reason sheet again; signing stays blocked server-side until a named reason is recorded. */}
        {!signed && mayDecideRx && (
          <div className={styles.signDock} data-testid="rx-sign-dock">
            {openWarnings > 0 && <span className={p.muted} role="status">{tx("resolveTheWarningFirst")}</span>}
            <button type="button" className={styles.completeBtn} onClick={signing.reviewAndSign} disabled={rxSaving} data-testid="rx-sign-dock-btn">{tx("reviewAndSign")}</button>
          </div>
        )}
        {drugKb && <p data-testid="drug-kb-attribution" className={p.kbNote}>{drugKb}</p>}

        {!(patient && age(patient.dob) >= 18) && <div className={styles.previousMeds}>
          <DoseCalculator key={entry.patientId} authedFetch={authedFetch} patientId={entry.patientId} queueEntryId={entry.id} canRecordWeight={can("clinical:edit")} onWeightRecorded={reloadCtx} />
        </div>}

        <div className={styles.previousMeds}>
          <div className={`${styles.rxTitle} ${styles.rxTitleSm}`}>{tx("favouriteRxSets")}</div>
          <FavouriteRxSetsPanel
            authedFetch={authedFetch} entryId={entry.id} locked={signed} items={rxItems} rxSets={rxSets}
            onError={pad.setRxError}
            onApplied={(rx) => { pad.applySaved(rx); pad.setRxError(null); }}
          />
        </div>

        <div className={styles.previousMeds}>
          <div className={`${styles.rxTitle} ${styles.rxTitleSmGap}`}>{tx("previousMedicines")}</div>
          <MedicinesList prescriptions={ctx.prescriptions} onRetry={reloadCtx} />
        </div>
      </div>

      {signing.showSignConfirm && (
        <Dialog title={tx("signPrescription")} onClose={() => signing.setShowSignConfirm(false)}>
          <p className={p.muted}>{tx("signingLocksThisPrescriptionAnd")}</p>
          <ul className={`${p.list} ${p.mtM}`}>
            {rxItems.filter((i) => i.drugName.trim()).map((i, n) => <li key={n}>{rxItemLine(i)}{i.instructions ? ` — ${i.instructions}` : ""}</li>)}
          </ul>
          {rxItems.some((i) => (i.warnings ?? []).some((w) => w.decision)) && (
            <div className={`${p.notice} ${p.noticeInfo} ${p.mtM}`} role="status">
              <Icon name="info" size={16} />
              <span>
                {tx("decisionsRecordedOnThisPrescription")}
                <ul className={p.noticeList}>
                  {rxItems.flatMap((i) => (i.warnings ?? []).flatMap((w) => (w.decision && w.kind !== "tele_rx" ? [(
                    <li key={`${i.drugName}-${w.kind}-${w.matched}`}>{i.drugName}: {g(WARNING_TITLE_ID[w.kind])} — {w.decision?.reasonLabel ?? w.decision?.reasonCode}{w.decision?.byName ? ` (${w.decision.byName})` : ""}</li>
                  )] : [])))}
                </ul>
              </span>
            </div>
          )}
          {advisoryItems.length > 0 && (
            <div className={`${p.notice} ${p.noticeWarn} ${p.mtM}`} role="alert">
              <Icon name="alert" size={16} />
              <span>
                {tx("advisoryWarningsOnThisPrescription")}
                <ul className={p.noticeList}>
                  {advisoryItems.map((i, n) => (
                    <li key={n}>{i.drugName}: {(i.warnings ?? []).flatMap((w) => (w.requiresDecision || w.tier === "hard_stop" || w.kind === "tele_rx" ? [] : [`${g(WARNING_TITLE_ID[w.kind]).toLowerCase()} — ${w.message}`])).join("; ")}</li>
                  ))}
                </ul>
                <label className={`${p.check} ${p.mtS}`}>
                  <input type="checkbox" checked={signing.signAck} onChange={(e) => signing.setSignAck(e.target.checked)} />
                  {tx("iHaveReviewedTheseWarnings")}
                </label>
              </span>
            </div>
          )}
          {signing.signError && <div className={`${p.notice} ${p.noticeDanger} ${p.mtM}`} role="alert">{signing.signError}</div>}
          <div className={p.dialogActions}>
            <button type="button" className={p.btn} onClick={() => signing.setShowSignConfirm(false)}>{tx("cancel")}</button>
            <button type="button" className={p.btnPrimary} onClick={signing.confirmSignRx} disabled={signing.signing || (advisoryItems.length > 0 && !signing.signAck)}>
              {signing.signing ? tx("signing") : tx("signPrescription")}
            </button>
          </div>
        </Dialog>
      )}

      {interrupt && rxItems[interrupt.index] && (
        <InterruptiveAlert warning={interrupt.warning} itemName={rxItems[interrupt.index].drugName} busy={signing.deciding} error={signing.alertError}
          onPick={(code) => void signing.pickReason(interrupt.index, interrupt.warning, code)} onDismiss={() => signing.dismissAlert(interrupt.index, interrupt.warning)} />
      )}

      {signing.override && rxItems[signing.override.index] && (
        <OverrideDialog item={rxItems[signing.override.index]} warning={signing.override.warning} doctorName={getIdentity()?.staffName ?? ""} busy={rxSaving || signing.deciding} error={signing.overrideError}
          onConfirm={signing.confirmOverride} onClose={() => signing.setOverride(null)} />
      )}
    </>
  );
}
