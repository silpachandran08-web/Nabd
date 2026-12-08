package com.nabd.hms.exchange.abdm;

import java.util.Map;

/** IDC-058: the push of an encrypted health-information package to the HIU's data-push URL (the URL comes from the request, so it is never trusted). */
interface HiuDataPush {

    /** True only for a URL this clinic may call: https, no credentials, the standard port, and a host that does not resolve to a loopback, private, link-local or unspecified address. */
    boolean acceptable(String url);

    /** @throws RuntimeException when the HIU did not accept the package (any non-2xx, timeout, open breaker): the caller retries or fails the request */
    void push(String url, Map<String, Object> payload);
}
