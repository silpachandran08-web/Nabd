import PlannedScreen from "../../../shell/PlannedScreen";
import PreauthBoard from "./PreauthBoard";

// FIN-037 billing.preauth. The visit comes from the checkout cover bar (?visitId=): a pre-auth is raised from a visit, never from a typed id.
export default async function Page({ searchParams }: { searchParams: Promise<{ visitId?: string | string[] }> }) {
  const v = (await searchParams).visitId;
  const visitId = Array.isArray(v) ? v[0] : v;
  return (
    <PlannedScreen id="billing-preauth">
      <PreauthBoard visitId={visitId && /^[0-9a-f-]{36}$/i.test(visitId) ? visitId : null} />
    </PlannedScreen>
  );
}
