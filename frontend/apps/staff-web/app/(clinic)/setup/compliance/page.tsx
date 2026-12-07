"use client";

import AccessGate from "../../../components/ui/AccessGate";
import ComplianceHealthCard from "../../../components/setup/ComplianceHealthCard";

// ADM-033 owner.setup Compliance health tab: the traffic-light card. compliance:view (the owner); other roles see the shared no-access state.
export default function ComplianceHealthTab() {
  return <AccessGate permission="compliance:view" surface="Compliance health"><ComplianceHealthCard /></AccessGate>;
}
