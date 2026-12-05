"use client";

import PlannedScreen from "../../shell/PlannedScreen";
import RecallCallbackList from "../../components/growth/RecallCallbackList";

// COM-055: the desk callback list (queue:view, same gate as the nav item); the call-outcome controls need queue:edit.
export default function Page() {
  return <PlannedScreen id="recalls"><main><RecallCallbackList /></main></PlannedScreen>;
}
