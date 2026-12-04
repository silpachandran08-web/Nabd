"use client";

import { useSearchParams } from "next/navigation";
import LabCollection from "../../../components/lab/LabCollection";
import PlannedScreen from "../../../shell/PlannedScreen";

// PHL-045: collection screen. Orders are passed through the queueEntryId query param (later: order id from route).
export default function Page() {
  const params = useSearchParams();
  const orderId = params.get("orderId") || "";
  
  return <PlannedScreen id="lab-collect">{orderId ? <LabCollection orderId={orderId} /> : <div>Order ID required</div>}</PlannedScreen>;
}
