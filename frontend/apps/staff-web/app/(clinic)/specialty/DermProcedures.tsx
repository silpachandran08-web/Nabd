"use client";

// CLN-048: the dermatology procedure catalogue and session form inside the specialty workspace. The visit comes from ?visit= (the
// consult's quick action); without it the catalogue still shows and the form says to open a visit first.
import { Suspense } from "react";
import { useSearchParams } from "next/navigation";
import Can from "../../components/ui/Can";
import ProcedureCatalogue, { useCatalogue } from "./ProcedureCatalogue";
import ProcedureSession from "./ProcedureSession";

const PROFILE = "DERM";

function Inner({ writable }: { writable: boolean }) {
  const visit = useSearchParams().get("visit");
  const q = useCatalogue(PROFILE);
  return (
    <>
      <ProcedureCatalogue profile={PROFILE} writable={writable} />
      {writable && q.data && q.data.items.length > 0 && <Can permission="specialty_derm:edit"><ProcedureSession items={q.data.items} visitId={visit} /></Can>}
    </>
  );
}

export default function DermProcedures({ writable }: { writable: boolean }) {
  return <Suspense fallback={null}><Inner writable={writable} /></Suspense>;
}
