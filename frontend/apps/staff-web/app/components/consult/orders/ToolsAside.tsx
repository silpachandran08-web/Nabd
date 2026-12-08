"use client";

// FEF-030: the side column of the workspace: prescription summary, doctor orders, PHL-043 lab tests, follow-up, package.
import { useTranslations } from "next-intl";
import Link from "next/link";
import { can } from "../../../lib/permissions";
import type { AuthedFetch, PatientDetail, PrescriptionItem, Row } from "../shared";
import AttachmentsPanel from "../AttachmentsPanel";
import DoctorOrders from "../DoctorOrders.tsx";
import NurseTasks from "./NurseTasks";
import FollowUpPanel from "../FollowUpPanel";
import type { Recall } from "../recall";
import PackageSessionCard from "../PackageSessionCard";
import TeleconsultPanel from "../TeleconsultPanel";
import LabTestsCard from "../LabTestsCard";
import RxSummary from "../rx/RxSummary";
import PanelBoundary from "../visit/PanelBoundary";
import styles from "../consult.module.css";
import p from "../consultParts.module.css";

type Props = {
  entry: Row; patient: PatientDetail | null; authedFetch: AuthedFetch; rxItems: PrescriptionItem[]; rxStatus: "draft" | "signed";
  onOpenRx: () => void; onFollowUp: (label: string | null | undefined) => void;
  /** COM-052: the visit doctor may set the recall; its state feeds the close summary. */
  canSetRecall: boolean; onRecall: (r: Recall | null | undefined) => void;
  /** CLN-045: quick consult shows the prescription and the follow-up in its own column, so they are not repeated here. */
  quick?: boolean;
};

/** The follow-up panel with its recall chips; the quick-consult column mounts the same one. */
export function FollowUp({ entry, authedFetch, onFollowUp, canSetRecall, onRecall }: Pick<Props, "entry" | "authedFetch" | "onFollowUp" | "canSetRecall" | "onRecall">) {
  return (
    <PanelBoundary panel="followUp">
      <FollowUpPanel key={entry.id} authedFetch={authedFetch} entryId={entry.id} doctorId={entry.doctorId} patientId={entry.patientId} onBooked={onFollowUp} canBook={can("queue:create")}
        recall={{ canSet: canSetRecall, canView: can("clinical:view"), onChange: onRecall }} />
    </PanelBoundary>
  );
}

export default function ToolsAside({ entry, patient, authedFetch, rxItems, rxStatus, onOpenRx, onFollowUp, canSetRecall, onRecall, quick = false }: Props) {
  const t = useTranslations("consult.toolsAside");
  return (
    <aside className={styles.tools} aria-label={t("contextualTools")}>
      {!quick && <PanelBoundary panel="rxSummary"><RxSummary items={rxItems} status={rxStatus} onOpen={onOpenRx} /></PanelBoundary>}
      <PanelBoundary panel="orders"><DoctorOrders authedFetch={authedFetch} queueEntryId={entry.id} /></PanelBoundary>
      <PanelBoundary panel="nurseTasks"><NurseTasks key={entry.id} queueEntryId={entry.id} patientId={entry.patientId} /></PanelBoundary>
      {can("clinical:view") && <PanelBoundary panel="attachments"><AttachmentsPanel key={entry.id} visitId={entry.id} canView canAttach={can("clinical:edit")} /></PanelBoundary>}
      {can("clinical:view") && <PanelBoundary panel="teleconsult"><TeleconsultPanel key={entry.id} entryId={entry.id} canEdit={can("clinical:edit")} /></PanelBoundary>}
      <PanelBoundary panel="labTests"><LabTestsCard key={entry.id} entry={entry} /></PanelBoundary>
      {!quick && <FollowUp {...{ entry, authedFetch, onFollowUp, canSetRecall, onRecall }} />}
      <section className={p.card} aria-label={t("package")}>
        <h3 className={p.cardTitle}>{t("package")}</h3>
        {patient && patient.activePackages > 0
          ? <p className={p.muted}>{t("activePackage", { activePackages: patient.activePackages })}{patient.activePackages === 1 ? "" : "s"}. <Link href="/packages" className={p.linkBtn}>{t("openPackages")}</Link></p>
          : <p className={p.muted}>{t("noActivePackage")}</p>}
        {can("packages:view") && <PanelBoundary panel="package"><PackageSessionCard authedFetch={authedFetch} patientId={entry.patientId} canRedeem={can("packages:edit")} /></PanelBoundary>}
      </section>
    </aside>
  );
}
