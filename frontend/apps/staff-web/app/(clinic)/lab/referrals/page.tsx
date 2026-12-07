"use client";

import LabReferrals from "../../../components/lab/LabReferrals";
import PlannedScreen from "../../../shell/PlannedScreen";

// PHL-058: referring doctors, their order volumes and report sharing.
export default function Page() {
  return <PlannedScreen id="lab-referrals"><LabReferrals /></PlannedScreen>;
}
