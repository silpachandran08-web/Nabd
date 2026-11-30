import PlannedScreen from "../../../shell/PlannedScreen";
import RefundsToSource from "../../../components/billing/RefundsToSource";

// FEF-057 route skeleton: the owning squad fills it (navRegistry names the owner). FIN-021 adds the approved refunds' refund-to-source panel.
export default function Page() {
  return <PlannedScreen id="billing-invoices"><RefundsToSource /></PlannedScreen>;
}
