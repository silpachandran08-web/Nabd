"use client";

import AccessGate from "../../../components/ui/AccessGate";
import SoloDone from "../../../components/solo/SoloDone";

// CLN-010 solo.done: close the visit, take payment and share the Rx / receipt from the phone (POST /visits/{id}/complete).
export default function SoloDonePage() {
  return (
    <AccessGate permission="billing:create" surface="Close visit">
      <SoloDone />
    </AccessGate>
  );
}
