package com.nabd.hms.identity.api;

/** IDC-057: the gateway-signature check of the ABDM HIP callbacks, for the exchange module's care-context callbacks (same check as Scan &amp; Share). */
public interface AbdmCallbackSignature {

    /** Throws ApiException 401 unless the bearer is signed by the ABDM gateway; fails closed when no key set is configured. */
    void require(String authorization);
}
