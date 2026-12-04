import PlannedScreen from "../../../shell/PlannedScreen";
import RefundsToSource from "../../../components/billing/RefundsToSource";
import RefundApprovals from "../../../components/checkout/RefundApprovals";

// FEF-057 route skeleton: the owning squad fills it (navRegistry names the owner). FIN-021 adds the approved refunds' refund-to-source panel; FIN-013 adds the refund approvals inbox (absent without billing:approve).
export default function Page() {
  return <PlannedScreen id="billing-invoices"><RefundApprovals /><RefundsToSource /></PlannedScreen>;
}
