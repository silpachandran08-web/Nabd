package com.nabd.hms.identity.api;

/** IDC-058: the check every anonymous /abdm/v3/hip/ callback makes first: the bearer must be signed by the ABDM gateway's key set. Fails closed (401) without a key set. */
public interface AbdmGatewayAuth {

    /** @throws com.nabd.hms.common.ApiException 401 'unauthorized' for a missing, malformed or unsigned token */
    void require(String authorization);
}
