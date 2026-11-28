"use client";

import { Suspense } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import DispenseRxOverlay from "../../../components/setup/DispenseRxOverlay";
import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";

// PHL-014: the one-action dispense of a signed e-Rx (?entry=<worklist entry id>). pharmacy:dispense holders only; the server refuses
// External and Hybrid clinics.
export default function DispensePage() {
  return (
    <AccessGate permission="pharmacy:dispense" surface="Dispense">
      <Suspense>
        <Inner />
      </Suspense>
    </AccessGate>
  );
}

function Inner() {
  const router = useRouter();
  const entry = useSearchParams().get("entry");
  return (
    <main className={setupStyles.page}>
      <h1 className={setupStyles.title}>Dispense</h1>
      {entry ? <DispenseRxOverlay entryId={entry} onClose={() => router.push("/pharmacy")} /> : <p className={setupStyles.subtitle}>Open a prescription from the worklist to dispense it.</p>}
    </main>
  );
}
