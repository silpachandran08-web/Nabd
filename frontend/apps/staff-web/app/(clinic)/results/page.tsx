import PlannedScreen from "../../shell/PlannedScreen";
import LabReportInbox from "../../components/lab/LabReportInbox";

// PHL-049: the doctor's lab results inbox (doctor.results).
export default function Page() {
  return <PlannedScreen id="results"><LabReportInbox /></PlannedScreen>;
}
