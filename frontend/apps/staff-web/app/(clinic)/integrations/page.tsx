import PlannedScreen from "../../shell/PlannedScreen";
import ChannelPolicy from "../../components/integrations/ChannelPolicy";
import WhatsAppConnect from "../../components/integrations/WhatsAppConnect";

// FEF-058: owner route skeleton (the connection cards come with their squad, see shell/navRegistry.ts).
// COM-017: the clinic connects its own WhatsApp number (the button is disabled with the upgrade path without the entitlement).
// COM-016: the WhatsApp channel exclusivity policy is shown here in plain words.
export default function Page() {
  return (
    <PlannedScreen id="integrations">
      <ChannelPolicy>
        <WhatsAppConnect />
      </ChannelPolicy>
    </PlannedScreen>
  );
}
