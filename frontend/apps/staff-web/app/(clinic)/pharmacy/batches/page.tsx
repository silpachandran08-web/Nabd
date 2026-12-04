"use client";

import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";
import StockScreen from "./StockScreen";

// PHL-005 (pharmacist.stock, overlay:batch): stock by batch with expiry, MRP and cost. pharmacy:view reads; the server refuses External mode.
export default function StockPage() {
  return (
    <AccessGate permission="pharmacy:view" surface="Stock">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Stock</h1>
        <p className={setupStyles.subtitle}>What is on the shelf, by item and batch, soonest expiry first.</p>
        <StockScreen />
      </main>
    </AccessGate>
  );
}
