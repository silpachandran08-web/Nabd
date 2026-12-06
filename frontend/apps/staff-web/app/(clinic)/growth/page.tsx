"use client";

import PlannedScreen from "../../shell/PlannedScreen";
import RecallRulesPanel from "../../components/growth/RecallRulesPanel";
import RecallResultsPanel from "../../components/growth/RecallResultsPanel";
import { usePermissions } from "../../lib/usePermissions";

// FEF-058 skeleton + COM-053: the Recalls rules table (setup:view); COM-055: the recall results (reports:view). Other Growth tabs stay with their owning stories; without setup:view the owner still gets the placeholder.
export default function Page() {
  const { can } = usePermissions();
  const rules = can("setup:view"), results = can("reports:view");
  return <PlannedScreen id="growth">{rules || results ? <main>{results && <RecallResultsPanel />}{rules && <RecallRulesPanel />}</main> : null}</PlannedScreen>;
}
