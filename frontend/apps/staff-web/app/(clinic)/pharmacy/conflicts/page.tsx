"use client";

import AccessGate from "../../../components/ui/AccessGate";
import setupStyles from "../../setup/setup.module.css";
import ConflictsScreen from "./ConflictsScreen";

// PHL-037 (pharmacist.pos, conflicts inbox): what an offline counter sale got wrong against the server, for review.
// GET /pharmacy/sync/conflicts and the resolve call need pharmacy:edit; without it the page never mounts or fetches.
export default function SyncConflictsPage() {
  return (
    <AccessGate permission="pharmacy:edit" surface="Sync conflicts">
      <main className={setupStyles.page}>
        <h1 className={setupStyles.title}>Sync conflicts</h1>
        <p className={setupStyles.subtitle}>Bills made offline that disagree with the server. The paid bill is never changed; each conflict is resolved here, on record.</p>
        <ConflictsScreen />
      </main>
    </AccessGate>
  );
}
