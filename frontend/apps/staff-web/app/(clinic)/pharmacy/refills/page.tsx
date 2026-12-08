"use client";

import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";
import RefillLane from "./RefillLane.tsx";

// PHL-015 / PHL-031: the refill lane. Needs pharmacy:dispense (the API's own permission); without it the page never mounts or fetches.
export default function RefillsPage() {
  return (
    <AccessGate permission="pharmacy:dispense" surface="Refills">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Refills</h1>
        <p className={setupStyles.subtitle}>Patients who asked for a refill. Approve a restricted medicine first, then mark it packed to tell the patient it is ready.</p>
        <RefillLane />
      </main>
    </AccessGate>
  );
}
