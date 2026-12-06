"use client";

import PlannedScreen from "../../shell/PlannedScreen";
import RecallRulesPanel from "../../components/growth/RecallRulesPanel";
import RecallResultsPanel from "../../components/growth/RecallResultsPanel";
import ReferralRewardsPanel from "../../components/growth/ReferralRewardsPanel";
import CampaignLinksPanel from "../../components/growth/CampaignLinksPanel";
import { usePermissions } from "../../lib/usePermissions";

// FEF-058 skeleton + COM-053: the Recalls rules table (setup:view); COM-055: the recall results (reports:view); COM-059: the Referral rewards settings and referrer table (setup:view, edit with setup:edit). ADM-053: tagged WhatsApp links (setup:edit; absent otherwise). Other Growth tabs stay with their owning stories; without setup:view the owner still gets the placeholder.
export default function Page() {
  const { can } = usePermissions();
  const rules = can("setup:view"), results = can("reports:view"), links = can("setup:edit");
  return <PlannedScreen id="growth">{rules || results || links ? <main>{results && <RecallResultsPanel />}{rules && <RecallRulesPanel />}{rules && <ReferralRewardsPanel />}{links && <CampaignLinksPanel />}</main> : null}</PlannedScreen>;
}
