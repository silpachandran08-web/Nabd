"use client";

import PharmacyReports from "../../../components/setup/PharmacyReports";
import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";

// PHL-030: owner-only (pharmacy:report): stock valuation, sales and margin, attach rate, movement history.
export default function PharmacyReportsPage() {
  return (
    <AccessGate permission="pharmacy:report" surface="Pharmacy reports">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Pharmacy reports</h1>
        <p className={setupStyles.subtitle}>What the shelf is worth, what sold and at what margin, and how often prescriptions are dispensed in-house.</p>
        <PharmacyReports />
      </main>
    </AccessGate>
  );
}
