"use client";

import LabFrontDesk from "../../../components/lab/LabFrontDesk";
import PlannedScreen from "../../../shell/PlannedScreen";

// PHL-057: the lab front desk (walk-in registration and billing in one screen).
export default function Page() {
  return <PlannedScreen id="lab-front-desk"><LabFrontDesk /></PlannedScreen>;
}
