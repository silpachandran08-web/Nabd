"use client";

import PrivacyNoticePanel from "../../../components/setup/PrivacyNoticePanel";
import GrievanceContactPanel from "../../../components/setup/GrievanceContactPanel";
import SharingSwitch from "../../../components/brandDirectory/SharingSwitch";

export default function PrivacyTab() {
  return (
    <>
      <GrievanceContactPanel />
      <PrivacyNoticePanel />
      <SharingSwitch />
    </>
  );
}
