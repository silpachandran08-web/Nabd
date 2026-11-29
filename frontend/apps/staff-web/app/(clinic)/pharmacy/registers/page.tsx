"use client";

import RegistersScreen from "../../../components/setup/RegistersScreen";
import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";

// PHL-022: pharmacist.registers. pharmacy:register holders only; the server refuses External mode.
export default function RegistersPage() {
  return (
    <AccessGate permission="pharmacy:register" surface="Controlled registers">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Controlled registers</h1>
        <p className={setupStyles.subtitle}>Entries are written with the dispense and cannot be edited. A mistake is fixed by a correction row that points at the original.</p>
        <RegistersScreen />
      </main>
    </AccessGate>
  );
}
