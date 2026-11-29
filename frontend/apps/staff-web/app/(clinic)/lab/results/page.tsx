"use client";

import { useSearchParams } from "next/navigation";
import LabResults from "../../../components/lab/LabResults";
import PlannedScreen from "../../../shell/PlannedScreen";

// PHL-047: result entry. ?sample=<accession or sample id> opens a sample directly (from the worklist).
export default function Page() {
  const sample = useSearchParams().get("sample") || "";
  return <PlannedScreen id="lab-results"><LabResults initialRef={sample} /></PlannedScreen>;
}
