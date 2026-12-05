"use client";

import PayablesScreen from "../../../components/setup/PayablesScreen";
import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";

// PHL-028: pharmacist.purchase, Payables. pharmacy:payables holders only (the owner); the server refuses External mode.
export default function PayablesPage() {
  return (
    <AccessGate permission="pharmacy:payables" surface="Supplier payables">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Supplier payables</h1>
        <p className={setupStyles.subtitle}>What is owed to each supplier: bills matched to receipts, payments, debit notes and ageing from the bill date.</p>
        <PayablesScreen />
      </main>
    </AccessGate>
  );
}
