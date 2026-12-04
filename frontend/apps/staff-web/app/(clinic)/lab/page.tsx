import PlannedScreen from "../../shell/PlannedScreen";
import Worklist from "./worklist/page";

// The lab home is the worklist (the nav's Worklist item points at /lab).
export default function Page() {
  return <PlannedScreen id="lab-worklist"><Worklist /></PlannedScreen>;
}
