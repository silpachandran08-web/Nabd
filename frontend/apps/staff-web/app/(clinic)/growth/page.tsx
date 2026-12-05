"use client";

import PlannedScreen from "../../shell/PlannedScreen";
import RecallRulesPanel from "../../components/growth/RecallRulesPanel";
import { usePermissions } from "../../lib/usePermissions";

// FEF-058 skeleton + COM-053: the Recalls rules table (setup:view). Other Growth tabs stay with their owning stories; without setup:view the owner still gets the placeholder.
export default function Page() {
  const { can } = usePermissions();
  return <PlannedScreen id="growth">{can("setup:view") ? <main><RecallRulesPanel /></main> : null}</PlannedScreen>;
}
