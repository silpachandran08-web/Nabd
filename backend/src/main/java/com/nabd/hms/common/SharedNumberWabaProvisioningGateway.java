package com.nabd.hms.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * COM-017: prod provisioning step. A new clinic sends from Nabd's shared sender until its owner connects its own number, so there is
 * nothing to create at Meta here; what the step must guarantee is that a sender exists to reach. With no Comms Gateway configured the
 * step fails (and the job retries) instead of reporting a clinic as ready that cannot message anyone. No network call: it runs inside the step's transaction.
 */
@Component
@Profile("prod")
public class SharedNumberWabaProvisioningGateway implements WabaProvisioningGateway {

    private final String gatewayUrl;

    SharedNumberWabaProvisioningGateway(@Value("${app.comms.gateway.base-url:}") String gatewayUrl) {
        this.gatewayUrl = gatewayUrl;
    }

    @Override
    public void provisionNumber(String tenantSlug) {
        if (gatewayUrl == null || gatewayUrl.isBlank()) {
            throw new IllegalStateException("WhatsApp provisioning needs the Comms Gateway (app.comms.gateway.base-url)");
        }
    }
}
