"use client";

import PurchaseScreen from "../../../components/setup/PurchaseScreen";
import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";

// PHL-025: pharmacist.purchase. pharmacy:purchase holders only; the server refuses External mode.
export default function PurchasePage() {
  return (
    <AccessGate permission="pharmacy:purchase" surface="Purchase">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Purchase</h1>
        <p className={setupStyles.subtitle}>Suggested quantities cover the reorder level plus 30-day sales over the lead time, less stock on hand and on order, rounded up to the supplier pack.</p>
        <PurchaseScreen />
      </main>
    </AccessGate>
  );
}
