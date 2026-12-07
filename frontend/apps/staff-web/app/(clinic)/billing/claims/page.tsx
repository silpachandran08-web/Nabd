import PlannedScreen from "../../../shell/PlannedScreen";
import ClaimsBoard from "./ClaimsBoard";

// FIN-038: the gate (permission and the insurance module) stays PlannedScreen's; the board mounts only after its first answer.
export default function Page() {
  return <PlannedScreen id="billing-claims"><ClaimsBoard /></PlannedScreen>;
}
