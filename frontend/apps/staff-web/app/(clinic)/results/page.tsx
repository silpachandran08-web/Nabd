import PlannedScreen from "../../shell/PlannedScreen";
import ResultsHome from "./ResultsHome";

// CLN-015: the doctor's results inbox (doctor.results); PHL-049's lab report list sits behind a tab for clinics with the lab module.
export default function Page() {
  return <PlannedScreen id="results"><ResultsHome /></PlannedScreen>;
}
