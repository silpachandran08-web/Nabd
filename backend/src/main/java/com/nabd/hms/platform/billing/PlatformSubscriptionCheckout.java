package com.nabd.hms.platform.billing;

import java.util.Map;

/**
 * PLG-LIVE: the port to a payment provider's recurring-subscription product for Nabd's own plans (Razorpay Subscriptions with UPI
 * autopay or card in India). Distinct from the clinic's patient-payment gateway (billing.gateway): different account, different
 * money. The call goes out over the network, so callers must not hold a database transaction.
 */
interface PlatformSubscriptionCheckout {

    /** @param providerRef the provider's subscription id; @param payUrl the hosted page where the owner authorises the autopay */
    record Created(String providerRef, String payUrl) {
    }

    String provider();

    /** Whether Nabd's own key and webhook secret are set; the checkout answers 503 PROVIDER_NOT_CONFIGURED otherwise. */
    boolean configured();

    /** @param providerPlanId the plan id configured at the provider for this Nabd plan; @param notes echoed back by the provider, never PHI */
    Created create(String providerPlanId, Map<String, String> notes);

    /** The provider's signature check over the raw webhook body (constant time); false when the secret is not configured. */
    boolean signatureValid(byte[] body, String signature);
}
